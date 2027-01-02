package com.godrivesync.drive.sync

import com.godrivesync.data.models.FileBinding
import com.godrivesync.data.models.FolderMapping
import com.godrivesync.data.models.LocalVersion
import com.godrivesync.drive.api.DriveExportCatalog
import com.godrivesync.drive.api.DriveExportFormat
import com.godrivesync.drive.api.DriveFileSummary
import com.godrivesync.drive.api.GoogleDocumentType
import com.godrivesync.drive.auth.CredentialException
import com.godrivesync.drive.sync.SyncOperation.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.file.Path

/**
 * Compara duas árvores já materializadas com os [bindings] confirmados. Uma instância pertence a
 * um único mapeamento e rodada. O planejamento reserva destinos em memória, sem escrever no disco.
 */
internal class SyncPlanner(
    mapping: FolderMapping,
    private val local: LocalTree,
    private val drive: DriveTree,
    bindings: List<FileBinding>,
    private val policy: SyncDirectionPolicy,
    private val protectedPaths: Set<Path>,
) {
    /** A política da #21 recebe caminhos absolutos, enquanto o inventário usa caminhos relativos. */
    private val root = Path.of(mapping.localFolderPath).normalize()

    /** A busca por caminho encontra substituições de ID. A busca por ID detecta movimentos no Drive. */
    private val binaries = bindings.filter { it.exportMimeType == null }.associateBy { it.relativePath }
    private val binaryIds = binaries.values.associateBy { it.driveFileId }

    /** Inclui saídas desmarcadas, ausentes e de originais que não aparecem mais na listagem. */
    private val exports = bindings.filter { it.exportMimeType != null }.groupBy { it.driveFileId }
    private val managed = bindings.filter { it.exportMimeType != null }.mapTo(mutableSetOf()) {
        root.resolve(it.relativePath)
    }

    /** Um destino novo não pode tomar o lugar de nenhum arquivo pessoal, binário ou vínculo anterior. */
    private val reserved = mutableSetOf<Path>().apply {
        addAll(local.folders)
        addAll(local.files.keys)
        addAll(drive.folders.keys)
        drive.files.forEach { (path, files) -> if (files.any { !it.isGoogleNative }) add(path) }
        bindings.forEach { add(it.relativePath) }
    }

    /**
     * Combina os caminhos dos dois lados. A ordenação por ID estabiliza os destinos de documentos
     * homônimos mesmo que a ordem das páginas mude. [catalog] é consultado só para saídas pendentes.
     */
    suspend fun compare(catalog: suspend () -> DriveExportCatalog): List<SyncOperation> = buildList {
        // Uma pasta no lugar de um arquivo torna inseguros tanto o destino quanto seus descendentes.
        check(drive.folders.keys.none { it in local.files } &&
            local.folders.none { path -> drive.files[path].orEmpty().any { !it.isGoogleNative } }) {
            "Um arquivo e uma pasta ocupam o mesmo caminho."
        }
        for (path in (drive.files.keys + local.files.keys).sorted()) {
            currentCoroutineContext().ensureActive()
            val items = drive.files[path].orEmpty().sortedBy { it.id }
            val binaryItems = items.filterNot { it.isGoogleNative }
            val previous = binaries[path]
            val version = local.files[path]
            if (binaryItems.isEmpty() && version != null) {
                localOnly(path, version, previous)?.let { add(it) }
            }
            for (item in binaryItems) {
                // Um ID confirmado distingue o antigo A.pdf dos seus homônimos. Nunca escolher o
                // primeiro resultado da API nem usar o nome para excluir um item não confirmado.
                val knownPath = binaryIds[item.id]?.relativePath
                val ambiguous = ((binaryItems.size > 1 || previous != null) && previous?.driveFileId != item.id) ||
                    (knownPath != null && knownPath != path) || root.resolve(path) in managed ||
                    root.resolve(path) in protectedPaths
                if (ambiguous) add(Conflict(path, SyncConflict.AMBIGUOUS_PATH, item))
                else compareBinary(path, item, version, previous)?.let { add(it) }
            }
            for (item in items) {
                val type = GoogleDocumentType.entries.find { it.mimeType == item.mimeType } ?: continue
                addAll(compareDocument(path, item, type, catalog))
            }
        }
    }

    /** Um caminho local novo cria um item. Perder de vista um ID já conhecido não autoriza recriá-lo. */
    private fun localOnly(path: Path, local: LocalVersion, previous: FileBinding?): SyncOperation? {
        if (root.resolve(path) in protectedPaths || !policy.allowsDriveChange(root.resolve(path), managed)) return null
        if (previous != null) return Conflict(path, SyncConflict.REMOTE_MISSING)
        // FileHandler pode estar escrevendo um temporário. Ele continua reservando espaço no
        // inventário local, mas não deve originar um upload, inclusive após uma interrupção.
        val name = path.fileName.toString()
        if (name.startsWith(PRESERVED_PREFIX)) return null
        if (name.startsWith(TRANSFER_TEMP_PREFIX) && name.endsWith(TRANSFER_TEMP_SUFFIX)) return null
        return upload(path, local, null)
    }

    /**
     * Antes da primeira confirmação, compara data e tamanho diretamente. Depois dela, compara cada
     * lado com seu próprio relógio, pois uma transferência pode ter deixado datas diferentes.
     */
    private fun compareBinary(
        path: Path, remote: DriveFileSummary, local: LocalVersion?, previous: FileBinding?,
    ): SyncOperation? {
        val writable = policy.allowsDriveChange(root.resolve(path), managed)
        if (local == null && (previous == null || !writable)) return Download(path, remote, null, previous)
        val time = remote.modifiedTime
        if (time == null || remote.size == null || remote.size < 0) {
            return Conflict(path, SyncConflict.INCOMPLETE_METADATA, remote)
        }

        if (previous != null) {
            val remoteChanged = time != previous.remoteModifiedTime || remote.size != previous.local.size
            val localChanged = local != previous.local
            return when {
                remoteChanged && localChanged -> Conflict(path, SyncConflict.BOTH_CHANGED, remote)
                local == null -> RemoveRemote(previous, remote)
                remoteChanged -> Download(path, remote, local, previous)
                !localChanged -> UpToDate(previous, remote)
                writable -> upload(path, local, remote)
                else -> null
            }
        }

        checkNotNull(local)
        return when {
            time > local.modifiedTime -> Download(path, remote, local, previous)
            time < local.modifiedTime -> if (writable) upload(path, local, remote) else null
            remote.size != local.size -> Conflict(path, SyncConflict.SAME_TIME_DIFFERENT_SIZE, remote)
            else -> UpToDate(FileBinding(remote.id, path, time, local), remote)
        }
    }

    /** Conserva o pai remoto conhecido, inclusive o ID da raiz quando não há subpasta no caminho. */
    private fun upload(path: Path, local: LocalVersion, remote: DriveFileSummary?) =
        Upload(path, local, remote, drive.folders[path.parent ?: Path.of("")], binaries[path])

    /**
     * Só a seleção decide o que remover. A falta de conversão no catálogo não altera a preferência,
     * não remove o arquivo e não invalida uma cópia que já esteja em dia.
     */
    private suspend fun compareDocument(
        base: Path, remote: DriveFileSummary, type: GoogleDocumentType, catalog: suspend () -> DriveExportCatalog,
    ): List<SyncOperation> = buildList {
        val selected = policy.exportFormatsFor(type)
        val copies = exports[remote.id].orEmpty().associateBy { checkNotNull(it.exportMimeType) }
        for (mime in (selected + copies.keys).sorted()) {
            val previous = copies[mime]
            val path = previous?.relativePath ?: newDestination(base, DriveExportFormat(mime))
            val version = local.files[path]
            // Um arquivo editado ou substituído pelo usuário continua fora da fila de upload.
            // A execução deve preservar essa divergência antes de retirar a cópia do caminho.
            val preserveLocal = version != null && version != previous?.local
            add(when {
                path in local.folders || path in drive.folders -> Conflict(path, SyncConflict.AMBIGUOUS_PATH, remote, mime)
                mime !in selected -> RemoveExport(checkNotNull(previous), preserveLocal, remote, version)
                remote.modifiedTime == null -> Conflict(path, SyncConflict.INCOMPLETE_METADATA, remote, mime)
                previous != null && previous.remoteModifiedTime == remote.modifiedTime && previous.local == version ->
                    UpToDate(previous, remote)
                else -> try {
                    if (catalog().formatsFor(type).none { it.mimeType == mime }) Unavailable(path, remote, mime)
                    else Export(path, remote, mime, previous, preserveLocal, version)
                } catch (failure: CredentialException) {
                    CatalogFailure(path, remote, mime, failure.statusCode)
                }
            })
        }
    }

    /** Reserva o primeiro nome livre, antes de planejar o próximo original, preservando a extensão. */
    private fun newDestination(base: Path, format: DriveExportFormat): Path {
        var number = 1
        while (true) {
            val path = format.destination(base, number++)
            if (root.resolve(path) !in protectedPaths && reserved.add(path)) return path
        }
    }
}
