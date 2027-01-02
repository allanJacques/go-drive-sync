package com.godrivesync.data.db.repositories

import com.godrivesync.data.db.tables.ExportedFilesTable
import com.godrivesync.data.db.tables.FolderMappingsTable
import com.godrivesync.data.db.tables.PendingSyncTable
import com.godrivesync.data.db.tables.SyncFileTable
import com.godrivesync.data.db.tables.SyncedFilesTable
import com.godrivesync.data.models.FileBinding
import com.godrivesync.data.models.FolderMapping
import com.godrivesync.data.models.LocalVersion
import com.godrivesync.data.models.PendingAction
import com.godrivesync.data.models.PendingSync
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Path
import java.time.Instant

/**
 * Guarda o último estado confirmado por arquivo, separado do histórico descartável.
 * Operações bloqueantes no [database] devem rodar em IO. Nenhuma delas transfere conteúdo.
 */
class SyncStateRepository(private val database: Database) {
    /**
     * Reúne apenas caminhos de exportações em raízes que se sobrepõem a outro mapeamento de [active].
     * Uma cópia de outra conta ou pasta pausada também ocupa espaço no disco. A consulta não expõe
     * IDs do Drive nem autoriza gerenciar essas cópias, apenas impede tratá-las como arquivos pessoais.
     */
    internal fun overlappingExports(active: List<FolderMapping>): Set<Path> = transaction(database) {
        val roots = active.associate { it.id to Path.of(it.localFolderPath).normalize() }
        val shared = FolderMappingsTable.select(FolderMappingsTable.id, FolderMappingsTable.localFolderPath)
            .associate { it[FolderMappingsTable.id] to Path.of(it[FolderMappingsTable.localFolderPath]).normalize() }
            .filter { (id, path) ->
                roots.any { (otherId, other) -> id != otherId && (path.startsWith(other) || other.startsWith(path)) }
            }
        if (shared.isEmpty()) return@transaction emptySet()
        val protected = ExportedFilesTable.select(ExportedFilesTable.mappingId, ExportedFilesTable.relativePath)
            .where { ExportedFilesTable.mappingId inList shared.keys }
            .mapTo(mutableSetOf()) {
                shared.getValue(it[ExportedFilesTable.mappingId]).resolve(it[ExportedFilesTable.relativePath]).normalize()
            }
        // Uma publicação pode ter sido interrompida após a troca no disco mas antes do commit.
        // A outra conta também deve respeitar essa reserva até a reconciliação da proprietária.
        PendingSyncTable.selectAll().where { PendingSyncTable.mappingId inList shared.keys }
            .filter { it[PendingSyncTable.exportMimeType] != null }
            .mapTo(protected) {
                shared.getValue(it[PendingSyncTable.mappingId]).resolve(it[PendingSyncTable.relativePath]).normalize()
            }
    }

    /** Materializa os vínculos das duas tabelas numa única transação curta, sem manter o H2 aberto na varredura. */
    fun bindings(mapping: FolderMapping): List<FileBinding> = transaction(database) {
        val id = lockMapping(mapping)
        listOf(SyncedFilesTable, ExportedFilesTable).flatMap { table ->
            table.selectAll().where { table.mappingId eq id }.map { it.toBinding(table) }
        }
    }

    /** Revalida o mapeamento e o dono do destino sem recarregar todo o inventário para cada arquivo. */
    internal fun bindingAt(mapping: FolderMapping, path: Path): FileBinding? = transaction(database) {
        val id = lockMapping(mapping, executing = true)
        listOf(SyncedFilesTable, ExportedFilesTable).firstNotNullOfOrNull { table ->
            table.selectAll().where { (table.mappingId eq id) and (table.relativePath eq path.toString()) }
                .singleOrNull()?.toBinding(table)
        }
    }

    /** Carrega intenções da raiz atual para reconciliação antes de elaborar um novo plano. */
    internal fun pending(mapping: FolderMapping): List<PendingSync> = transaction(database) {
        val id = lockMapping(mapping, executing = true)
        PendingSyncTable.selectAll().where { PendingSyncTable.mappingId eq id }.map { it.toPending() }
    }

    /** Persiste a identidade antes da operação. Repetir a mesma intenção mantém o ID reservado. */
    internal fun begin(mapping: FolderMapping, item: PendingSync): Unit = transaction(database) {
        val id = lockMapping(mapping, executing = true)
        val existing = PendingSyncTable.selectAll().where { pendingKey(id, item) }.singleOrNull()
        if (existing != null) {
            val original = existing.toPending()
            if (original == item) return@transaction
            // A releitura por ID confirmou que a criação não apareceu no Drive. Se o usuário
            // editou o arquivo, a nova tentativa guarda a versão atual sob a MESMA reserva.
            check(original.action == PendingAction.CREATE && item.action == PendingAction.CREATE &&
                original.id == item.id && original.parentId == item.parentId) {
                "Já existe outra operação pendente para este caminho."
            }
            PendingSyncTable.deleteWhere { pendingKey(id, item) }
        }
        PendingSyncTable.insert {
            it[mappingId] = id
            it[relativePath] = item.path.toString()
            it[operation] = item.action.name
            it[driveFileId] = item.id
            it[parentId] = item.parentId
            it[exportMimeType] = item.exportMime
            it[remoteModifiedMs] = item.remoteTime?.toEpochMilli()
            it[localModifiedMs] = item.local?.modifiedTime?.toEpochMilli()
            it[localSize] = item.local?.size
            it[sha256] = item.sha256
        }
    }

    /**
     * Finaliza a intenção e o vínculo na mesma transação. [confirmed] registra uma transferência,
     * [removed] libera o ID enviado à lixeira. Sem ambos, encerra só a intenção já reconciliada.
     */
    internal fun finish(
        mapping: FolderMapping, item: PendingSync, confirmed: FileBinding? = null, removed: FileBinding? = null,
    ): Unit = transaction(database) {
        val id = lockMapping(mapping, executing = true)
        check(PendingSyncTable.selectAll().where { pendingKey(id, item) }.single().toPending() == item)
        // O Exposed reutiliza a transação externa ao chamar confirm/forget com o mesmo banco.
        if (confirmed != null) confirm(mapping, confirmed)
        if (removed != null) check(forget(mapping, removed))
        check(PendingSyncTable.deleteWhere { pendingKey(id, item) } == 1)
    }

    /** A chave natural evita duas criações para o mesmo caminho do mesmo mapeamento. */
    private fun pendingKey(id: Int, item: PendingSync) =
        (PendingSyncTable.mappingId eq id) and (PendingSyncTable.relativePath eq item.path.toString())

    /** Reconstrói versões com a mesma precisão de milissegundos usada na comparação. */
    private fun ResultRow.toPending(): PendingSync = with(PendingSyncTable) {
        PendingSync(Path.of(get(relativePath)), PendingAction.valueOf(get(operation)), get(driveFileId),
            get(parentId), get(exportMimeType), get(remoteModifiedMs)?.let(Instant::ofEpochMilli),
            get(localSize)?.let { LocalVersion(it, Instant.ofEpochMilli(checkNotNull(get(localModifiedMs)))) },
            get(sha256))
    }

    /**
     * Confirma [file] depois de verificar a conclusão da operação. Repetir a confirmação é seguro.
     * A linha do mapeamento serializa as duas tabelas para impedir que um caminho tenha dois donos.
     * Falha de restrição desfaz também a remoção do registro anterior.
     */
    fun confirm(mapping: FolderMapping, file: FileBinding): Unit = transaction(database) {
        val id = lockMapping(mapping)
        val table = if (file.exportMimeType == null) SyncedFilesTable else ExportedFilesTable
        val other = if (table == SyncedFilesTable) ExportedFilesTable else SyncedFilesTable
        require(other.selectAll().where {
            (other.mappingId eq id) and (other.relativePath eq file.relativePath.toString())
        }.empty()) { "O caminho pertence a outro arquivo sincronizado." }

        table.deleteWhere { table.key(id, file) }
        table.insert {
            it[table.mappingId] = id
            it[table.driveFileId] = file.driveFileId
            it[table.relativePath] = file.relativePath.toString()
            it[table.remoteModifiedMs] = file.remoteModifiedTime.toEpochMilli()
            it[table.localModifiedMs] = file.local.modifiedTime.toEpochMilli()
            it[table.localSize] = file.local.size
            if (file.exportMimeType != null) it[ExportedFilesTable.exportMimeType] = file.exportMimeType
        }
    }

    /** Libera o vínculo após remoção confirmada. Uma conclusão atrasada não libera uma versão mais nova. */
    fun forget(mapping: FolderMapping, expected: FileBinding): Boolean = transaction(database) {
        val id = lockMapping(mapping)
        val table = if (expected.exportMimeType == null) SyncedFilesTable else ExportedFilesTable
        val key = table.key(id, expected)
        if (table.selectAll().where { key }.singleOrNull()?.toBinding(table) != expected) return@transaction false
        table.deleteWhere { key } == 1
    }

    /** Confere a conta e as duas raízes antes de aceitar resultados de uma varredura anterior à edição. */
    private fun lockMapping(mapping: FolderMapping, executing: Boolean = false): Int {
        val id = requireNotNull(mapping.id)
        val row = FolderMappingsTable.selectAll().where { FolderMappingsTable.id eq id }.forUpdate().singleOrNull()
        require(row != null && row[FolderMappingsTable.accountId] == mapping.accountId &&
            row[FolderMappingsTable.driveFolderId] == mapping.driveFolderId &&
            row[FolderMappingsTable.localFolderPath] == mapping.localFolderPath) {
            "O mapeamento foi removido, mudou de pasta ou pertence a outra conta."
        }
        if (executing) check(row[FolderMappingsTable.enabled] &&
            row[FolderMappingsTable.syncDirection] == mapping.syncDirection.name) {
            "A direção ou a ativação mudou durante a sincronização."
        }
        return id
    }

    /** Compõe a chave da V3. Dois formatos do mesmo original podem avançar independentemente. */
    private fun SyncFileTable.key(id: Int, file: FileBinding) =
        ((mappingId eq id) and (driveFileId eq file.driveFileId)).let { key ->
            if (file.exportMimeType == null) key else key and (ExportedFilesTable.exportMimeType eq file.exportMimeType)
        }

    /** Reconstrói os instantes UTC e o caminho ainda relativo ao mapeamento. */
    private fun ResultRow.toBinding(table: SyncFileTable) = FileBinding(
        this[table.driveFileId], Path.of(this[table.relativePath]), Instant.ofEpochMilli(this[table.remoteModifiedMs]),
        LocalVersion(this[table.localSize], Instant.ofEpochMilli(this[table.localModifiedMs])),
        if (table == ExportedFilesTable) this[ExportedFilesTable.exportMimeType] else null,
    )
}
