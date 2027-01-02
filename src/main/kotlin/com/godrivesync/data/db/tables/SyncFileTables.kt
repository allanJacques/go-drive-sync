package com.godrivesync.data.db.tables

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

/** Colunas comuns aos dois inventários da V3. Cada objeto concreto descreve uma tabela independente. */
sealed class SyncFileTable(name: String) : Table(name) {
    /** O mapeamento determina a conta e a raiz local. Excluí-lo descarta os vínculos dependentes. */
    val mappingId = reference("mapping_id", FolderMappingsTable.id, onDelete = ReferenceOption.CASCADE)

    /** Identidade estável para distinguir inclusive homônimos na mesma pasta. */
    val driveFileId = varchar("drive_file_id", 100)

    /** Destino relativo à raiz local, exclusivo dentro do mapeamento. */
    val relativePath = text("relative_path")

    /** Instante remoto em milissegundos desde 1970 UTC na última conclusão. */
    val remoteModifiedMs = long("remote_modified_ms")

    /** Instante medido no computador após a transferência, na mesma unidade. */
    val localModifiedMs = long("local_modified_ms")

    /** Quantidade de bytes da cópia local confirmada. */
    val localSize = long("local_size")

    init {
        uniqueIndex(mappingId, relativePath)
    }
}

/** Um binário confirmado por ID do Drive no mapeamento. */
object SyncedFilesTable : SyncFileTable("synced_files") {
    override val primaryKey = PrimaryKey(mappingId, driveFileId)
}

/** Uma linha por formato efetivamente exportado do original, independente das preferências atuais. */
object ExportedFilesTable : SyncFileTable("exported_files") {
    /** MIME passado ao endpoint de exportação, inclusive para formatos sem extensão conhecida. */
    val exportMimeType = text("export_mime_type")

    override val primaryKey = PrimaryKey(mappingId, driveFileId, exportMimeType)
}

/** Diário operacional da V4. Mesmo após reinício, uma intenção pertence a uma única raiz e caminho. */
internal object PendingSyncTable : Table("pending_sync") {
    /** Chave da operação em andamento e identidade reservada ou previamente confirmada no Drive. */
    val mappingId = reference("mapping_id", FolderMappingsTable.id, onDelete = ReferenceOption.CASCADE)
    val relativePath = text("relative_path")
    val operation = varchar("operation", 12)
    val driveFileId = varchar("drive_file_id", 100)
    val parentId = varchar("parent_id", 100).nullable()
    val exportMimeType = text("export_mime_type").nullable()

    /** Versões do conteúdo e resumo para reconhecer uma publicação já concluída fora do H2. */
    val remoteModifiedMs = long("remote_modified_ms").nullable()
    val localModifiedMs = long("local_modified_ms").nullable()
    val localSize = long("local_size").nullable()
    val sha256 = varchar("sha256", 64).nullable()
    override val primaryKey = PrimaryKey(mappingId, relativePath)
}
