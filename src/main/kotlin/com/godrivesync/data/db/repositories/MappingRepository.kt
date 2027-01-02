package com.godrivesync.data.db.repositories

import com.godrivesync.data.db.tables.ExportedFilesTable
import com.godrivesync.data.db.tables.FolderMappingsTable
import com.godrivesync.data.db.tables.SyncedFilesTable
import com.godrivesync.data.db.tables.PendingSyncTable
import com.godrivesync.data.db.tables.SyncHistoryTable
import com.godrivesync.data.models.FolderMapping
import com.godrivesync.data.models.SyncDirection
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/**
 * CRUD bloqueante dos mapeamentos no [database] explícito, sem acessar Drive ou pastas locais.
 * Após abrir a UI, chamar em Dispatchers.IO. Resultados são valores independentes da transação.
 * A conta proprietária é imutável para preservar a coerência de registros históricos existentes.
 */
class MappingRepository(private val database: Database) {
    /** Insere [mapping] com ID null e devolve a fotografia persistida; a FK exige uma conta existente. */
    fun save(mapping: FolderMapping): FolderMapping = transaction(database) {
        require(mapping.id == null) { "Novo mapeamento deve ter ID null; use update para editar." }
        val id = FolderMappingsTable.insert {
            it[accountId] = mapping.accountId
            writeValues(it, mapping)
        }[FolderMappingsTable.id]
        FolderMappingsTable.selectAll().where { FolderMappingsTable.id eq id }.single().toMapping()
    }

    /** Lista apenas os vínculos de [accountId], inclusive pausados, ordenados por ID crescente. */
    fun findByAccountId(accountId: Int): List<FolderMapping> = transaction(database) {
        FolderMappingsTable.selectAll().where { FolderMappingsTable.accountId eq accountId }
            .orderBy(FolderMappingsTable.id).map { it.toMapping() }
    }

    /**
     * Atualiza campos editáveis de [mapping]; exige ID preenchido e retorna false se ele não existir.
     * Tentar trocar accountId causa IllegalArgumentException, sem modificar a linha.
     * O dono nunca é escrito no update, inclusive em chamadas concorrentes.
     */
    fun update(mapping: FolderMapping): Boolean = transaction(database) {
        val id = requireNotNull(mapping.id) { "Atualização exige o ID do mapeamento." }
        val existing = FolderMappingsTable.selectAll().where { FolderMappingsTable.id eq id }.forUpdate().singleOrNull()
            ?: return@transaction false
        require(existing[FolderMappingsTable.accountId] == mapping.accountId) {
            "Não é permitido trocar a conta de um mapeamento existente."
        }
        clearIfRootsChanged(existing, mapping.driveFolderId, mapping.localFolderPath)
        FolderMappingsTable.update({ FolderMappingsTable.id eq id }) { writeValues(it, mapping) } > 0
    }

    /** Remove [id] ou retorna false se ausente; histórico vinculado impede a exclusão pela FK RESTRICT. */
    fun delete(id: Int): Boolean = transaction(database) {
        FolderMappingsTable.deleteWhere { FolderMappingsTable.id eq id } > 0
    }

    /**
     * Atualiza as pastas do vínculo de [accountId] e, se informada, a [newDirection].
     * Omitir a direção no UPDATE preserva uma mudança concorrente ao editar só as pastas.
     * A releitura na mesma transação devolve também a pausa e a data atuais.
     */
    fun updateFolders(
        accountId: Int, id: Int, driveId: String, name: String, path: String, newDirection: SyncDirection? = null,
    ): FolderMapping =
        transaction(database) {
            val target = (FolderMappingsTable.id eq id) and (FolderMappingsTable.accountId eq accountId)
            val existing = checkNotNull(FolderMappingsTable.selectAll().where { target }.forUpdate().singleOrNull()) {
                "Mapeamento ausente nesta conta."
            }
            clearIfRootsChanged(existing, driveId, path)
            check(FolderMappingsTable.update({ target }) {
                it[driveFolderId] = driveId
                it[driveFolderName] = name
                it[localFolderPath] = path
                if (newDirection != null) it[syncDirection] = newDirection.name
            } == 1) { "Mapeamento ausente nesta conta." }
            FolderMappingsTable.selectAll().where { target }.single().toMapping()
        }

    /**
     * Executa a remoção confirmada na tela. Desvincula o histórico e exclui a configuração em
     * uma transação. Se o vínculo sumir ou pertencer a outra conta, o H2 desfaz a operação.
     */
    fun removeKeepingHistory(accountId: Int, id: Int): Unit = transaction(database) {
        SyncHistoryTable.update({ (SyncHistoryTable.mappingId eq id) and (SyncHistoryTable.accountId eq accountId) }) {
            it[mappingId] = null
        }
        check(FolderMappingsTable.deleteWhere {
            (FolderMappingsTable.id eq id) and (FolderMappingsTable.accountId eq accountId)
        } == 1) { "Mapeamento ausente nesta conta." }
    }

    /** Altera somente a pausa/ativação de [id]; retorna false se o mapeamento não existir. */
    fun setEnabled(id: Int, enabled: Boolean): Boolean = transaction(database) {
        FolderMappingsTable.update({ FolderMappingsTable.id eq id }) {
            it[FolderMappingsTable.enabled] = enabled
        } > 0
    }

    /**
     * Trocar uma das raízes inicia outro inventário. Uma ausência na nova pasta jamais comprova
     * uma exclusão na antiga. A transação da edição preserva arquivos, histórico e simples mudanças
     * de nome, pausa ou direção. A exclusão do mapeamento em si usa as FKs em cascata da V3 e V4.
     */
    private fun clearIfRootsChanged(existing: ResultRow, driveId: String, path: String) {
        if (existing[FolderMappingsTable.driveFolderId] == driveId &&
            existing[FolderMappingsTable.localFolderPath] == path) return
        val id = existing[FolderMappingsTable.id]
        PendingSyncTable.deleteWhere { mappingId eq id }
        SyncedFilesTable.deleteWhere { mappingId eq id }
        ExportedFilesTable.deleteWhere { mappingId eq id }
    }

    /** Compartilha campos editáveis entre inserção e atualização, mantendo identidade e dono separados. */
    private fun writeValues(statement: UpdateBuilder<*>, mapping: FolderMapping) {
        statement[FolderMappingsTable.driveFolderId] = mapping.driveFolderId
        statement[FolderMappingsTable.driveFolderName] = mapping.driveFolderName
        statement[FolderMappingsTable.localFolderPath] = mapping.localFolderPath
        statement[FolderMappingsTable.syncDirection] = mapping.syncDirection.name
        statement[FolderMappingsTable.lastSync] = mapping.lastSync
        statement[FolderMappingsTable.enabled] = mapping.enabled
    }

    /** Materializa a linha; uma direção desconhecida gravada por SQL externo falha explicitamente. */
    private fun ResultRow.toMapping(): FolderMapping = FolderMapping(
        id = this[FolderMappingsTable.id],
        accountId = this[FolderMappingsTable.accountId],
        driveFolderId = this[FolderMappingsTable.driveFolderId],
        driveFolderName = this[FolderMappingsTable.driveFolderName],
        localFolderPath = this[FolderMappingsTable.localFolderPath],
        syncDirection = SyncDirection.valueOf(this[FolderMappingsTable.syncDirection]),
        lastSync = this[FolderMappingsTable.lastSync],
        enabled = this[FolderMappingsTable.enabled],
    )
}
