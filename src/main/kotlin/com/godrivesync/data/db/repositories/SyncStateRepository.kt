package com.godrivesync.data.db.repositories

import com.godrivesync.data.db.tables.ExportedFilesTable
import com.godrivesync.data.db.tables.FolderMappingsTable
import com.godrivesync.data.db.tables.SyncFileTable
import com.godrivesync.data.db.tables.SyncedFilesTable
import com.godrivesync.data.models.FileBinding
import com.godrivesync.data.models.FolderMapping
import com.godrivesync.data.models.LocalVersion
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
        ExportedFilesTable.select(ExportedFilesTable.mappingId, ExportedFilesTable.relativePath)
            .where { ExportedFilesTable.mappingId inList shared.keys }
            .mapTo(mutableSetOf()) {
                shared.getValue(it[ExportedFilesTable.mappingId]).resolve(it[ExportedFilesTable.relativePath]).normalize()
            }
    }

    /** Materializa os vínculos das duas tabelas numa única transação curta, sem manter o H2 aberto na varredura. */
    fun bindings(mapping: FolderMapping): List<FileBinding> = transaction(database) {
        val id = lockMapping(mapping)
        listOf(SyncedFilesTable, ExportedFilesTable).flatMap { table ->
            table.selectAll().where { table.mappingId eq id }.map { it.toBinding(table) }
        }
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
    private fun lockMapping(mapping: FolderMapping): Int {
        val id = requireNotNull(mapping.id)
        val row = FolderMappingsTable.selectAll().where { FolderMappingsTable.id eq id }.forUpdate().singleOrNull()
        require(row != null && row[FolderMappingsTable.accountId] == mapping.accountId &&
            row[FolderMappingsTable.driveFolderId] == mapping.driveFolderId &&
            row[FolderMappingsTable.localFolderPath] == mapping.localFolderPath) {
            "O mapeamento foi removido, mudou de pasta ou pertence a outra conta."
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
