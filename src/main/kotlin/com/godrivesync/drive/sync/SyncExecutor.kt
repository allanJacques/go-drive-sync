package com.godrivesync.drive.sync

import com.godrivesync.data.db.repositories.SyncStateRepository
import com.godrivesync.data.models.*
import com.godrivesync.drive.api.*
import com.godrivesync.drive.auth.CredentialException
import com.godrivesync.drive.sync.SyncOperation.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Files
import java.nio.file.Path

/**
 * Executa decisões de uma única rodada. A fila já protege o caminho absoluto de cada item.
 * A seleção é lida novamente na publicação, pois pode mudar enquanto o Drive envia o conteúdo.
 */
internal class SyncExecutor(
    private val client: DriveApiClient,
    private val state: SyncStateRepository,
    private val selection: () -> Map<GoogleDocumentType, Set<String>>,
) {
    /** Recursos compartilhados pelos consumidores. Somente a resolução das subpastas usa [folderLock]. */
    private val files = FileHandler(client)
    private val journal = SyncJournal(client, state)
    private val folderLock = Mutex()
    private val folders = mutableMapOf<Pair<String, String>, String>()

    /** Reconcilia os efeitos já iniciados antes de realizar a nova varredura. */
    suspend fun recover(mapping: FolderMapping) = journal.recover(mapping)

    /**
     * Devolve exatamente um resultado por operação encerrada. Falhas de um formato não cancelam
     * irmãos. CancellationException, por outro lado, precisa subir até o dono da rodada.
     */
    suspend fun execute(mapping: FolderMapping, operation: SyncOperation): SyncEvent {
        val result = SyncEvent(mapping.accountId, checkNotNull(mapping.id), operation, SyncOutcome.SUCCESS)
        return try {
            currentCoroutineContext().ensureActive()
            val target = mapping.destination(operation.path)
            when (operation) {
                is Conflict -> result.copy(outcome = SyncOutcome.SKIPPED, message = "Conflito preservado.")
                is RecoveryFailure -> result.copy(outcome = SyncOutcome.FAILED, driveFileId = operation.driveFileId,
                    message = "Não foi possível confirmar a operação anterior. O caminho foi preservado.")
                is CatalogFailure -> result.copy(outcome = SyncOutcome.FAILED,
                    message = "Não foi possível consultar os formatos disponíveis.",
                    stage = DriveExportStage.CATALOG, statusCode = operation.statusCode)
                is Unavailable -> {
                    requireSelection(mapping, operation.remote, operation.mimeType, true)
                    throw DriveExportException(operation.reason, operation.remote.mimeType, operation.mimeType,
                        DriveExportStage.CATALOG)
                }
                is UpToDate -> {
                    val existing = state.bindingAt(mapping, operation.path)
                    check(existing == null || existing == operation.binding)
                    check(target.version() == operation.binding.local)
                    if (existing == null) state.confirm(mapping, operation.binding)
                    result
                }
                is Download -> receive(mapping, result, operation.remote, operation.previous, operation.local)
                is Export -> receive(mapping, result, operation.remote, operation.previous, operation.local,
                    operation.mimeType, operation.preserveLocal)
                is RemoveExport -> {
                    check(state.bindingAt(mapping, operation.path) == operation.previous)
                    val current = target.version()
                    check(current == null || current == operation.local)
                    requireSelection(mapping, operation.remote, checkNotNull(operation.previous.exportMimeType), false)
                    if (current != null) {
                        check(target.version() == current)
                        if (operation.preserveLocal) target.preserve() else Files.delete(target)
                    }
                    check(state.forget(mapping, operation.previous))
                    result
                }
                is Upload -> upload(mapping, result, operation)
                is RemoveRemote -> {
                    verifyRemote(operation.remote)
                    checkWritable(mapping, target, operation.previous, null)
                    val item = PendingSync(operation.path, PendingAction.TRASH, operation.remote.id,
                        remoteTime = operation.previous.remoteModifiedTime)
                    state.begin(mapping, item)
                    client.trashFile(item.id)
                    state.finish(mapping, item, removed = operation.previous)
                    result
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SelectionChanged) {
            result.copy(outcome = SyncOutcome.SKIPPED, message = "A seleção de formatos mudou.")
        } catch (failure: DriveExportException) {
            result.copy(outcome = SyncOutcome.FAILED, message = failure.message, reason = failure.reason,
                stage = failure.stage, statusCode = failure.statusCode)
        } catch (failure: CredentialException) {
            result.copy(outcome = SyncOutcome.FAILED, message = failure.message, statusCode = failure.statusCode)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            result.copy(outcome = SyncOutcome.FAILED, message = "Não foi possível concluir a operação com segurança.")
        }
    }

    /** Um plano superado pela seleção do usuário deve ser ignorado sem produzir falha de conversão. */
    private class SelectionChanged : Exception()

    /** Distingue a escolha atual do catálogo de formatos disponíveis no servidor. */
    private fun requireSelection(mapping: FolderMapping, remote: DriveFileSummary, mime: String, expected: Boolean) {
        val policy = SyncDirectionPolicy(mapping.syncDirection, selection())
        val selected = policy.exportFormatsFor(GoogleDocumentType.fromMimeType(remote.mimeType))
        if ((mime in selected) != expected) throw SelectionChanged()
    }

    /** Confere também o pai e o nome para não modificar um item movido após a comparação. */
    private suspend fun verifyRemote(expected: DriveFileSummary) {
        val current = checkNotNull(client.inspectFile(expected.id))
        check(!current.trashed && current.file == expected)
    }

    /** A cópia local só é substituída depois de receber a mídia completa e validar ambas as versões. */
    private suspend fun receive(
        mapping: FolderMapping, result: SyncEvent, remote: DriveFileSummary, previous: FileBinding?,
        local: LocalVersion?, mime: String? = null, preserve: Boolean = false,
    ): SyncEvent {
        val path = result.operation.path
        val target = mapping.destination(path)
        val time = checkNotNull(remote.modifiedTime)
        if (mime != null) requireSelection(mapping, remote, mime, true)
        check(state.bindingAt(mapping, path) == previous && target.version() == local)
        lateinit var item: PendingSync
        files.receive(target, remote.id, remote.mimeType, mime) { temporary ->
            val version = checkNotNull(temporary.version())
            if (mime == null && remote.size != null) check(version.size == remote.size)
            val digest = temporary.checksum()
            verifyRemote(remote)
            check(state.bindingAt(mapping, path) == previous && mapping.destination(path).version() == local)
            check(target !in state.overlappingExports(listOf(mapping)))
            item = PendingSync(path, PendingAction.PUBLISH, remote.id, exportMime = mime,
                remoteTime = time, local = version, sha256 = digest)
            state.begin(mapping, item)
            currentCoroutineContext().ensureActive()
            if (mime != null) requireSelection(mapping, remote, mime, true)
            check(mapping.destination(path).version() == local)
            if (preserve) target.preserve()
        }
        val actual = checkNotNull(item.local)
        check(target.version() == actual)
        state.finish(mapping, item, FileBinding(remote.id, path, time, actual, mime))
        return result.copy(bytes = actual.size)
    }

    /** Revalida direção, ausência/versão local, vínculo e cópias protegidas de outras raízes. */
    private fun checkWritable(mapping: FolderMapping, target: Path, previous: FileBinding?, local: LocalVersion?) {
        val path = Path.of(mapping.localFolderPath).normalize().relativize(target)
        check(mapping.syncDirection == SyncDirection.BIDIRECTIONAL)
        check(state.bindingAt(mapping, path) == previous && previous?.exportMimeType == null)
        check(target !in state.overlappingExports(listOf(mapping)))
        check(mapping.destination(path).version() == local)
    }

    /**
     * Reaproveita uma reserva persistida. A confirmação usa a data real devolvida pelo Drive,
     * que pode diferir do relógio local. Uma resposta perdida mantém a intenção para a recuperação.
     */
    private suspend fun upload(mapping: FolderMapping, result: SyncEvent, operation: Upload): SyncEvent {
        val target = mapping.destination(operation.path)
        checkWritable(mapping, target, operation.previous, operation.local)
        val parent = parentFolder(mapping, operation)
        val digest = target.checksum()
        val existing = operation.remote
        val reserved = journal.reservation(mapping, operation.path)
        val id = existing?.id ?: reserved?.id ?: client.reserveId()
        if (existing != null) verifyRemote(existing)
        val action = if (existing == null) PendingAction.CREATE else PendingAction.UPDATE
        val item = PendingSync(operation.path, action, id, parent, remoteTime = existing?.modifiedTime,
            local = operation.local, sha256 = digest)
        checkWritable(mapping, target, operation.previous, operation.local)
        state.begin(mapping, item)
        files.send(target, parent, id.takeIf { existing == null }, existing?.id)
        val saved = checkNotNull(client.inspectFile(id))
        val file = saved.file
        check(!saved.trashed && !file.isGoogleNative && file.size == operation.local.size &&
            file.name == target.fileName.toString() && parent in file.parents &&
            (saved.sha256 == null || saved.sha256 == digest) && target.version() == operation.local)
        state.finish(mapping, item, FileBinding(id, operation.path, checkNotNull(file.modifiedTime), operation.local))
        return result.copy(driveFileId = id, bytes = operation.local.size)
    }

    /**
     * O caminho vazio é a raiz. Duas transferências para uma subpasta nova compartilham a criação.
     * "root" é um apelido da API, enquanto os metadados dos filhos sempre trazem o ID concreto.
     */
    private suspend fun parentFolder(mapping: FolderMapping, upload: Upload): String {
        val known = upload.parentFolderId
        if (known != null && known != "root") return known
        return folderLock.withLock {
            var parent = mapping.driveFolderId
            if (parent == "root") {
                parent = folders.getOrPut("root" to "") { checkNotNull(client.inspectFile("root")).file.id }
            }
            var path = Path.of("")
            for (component in upload.path.parent ?: emptyList<Path>()) {
                path = path.resolve(component)
                val name = component.toString()
                parent = folders.getOrPut(parent to name) {
                    val matches = client.listFiles(parent).filter { it.name == name }
                    if (matches.isNotEmpty()) {
                        matches.single().also { check(it.isFolder) }.id
                    } else {
                        val id = journal.reservation(mapping, path)?.id ?: client.reserveId()
                        val item = PendingSync(path, PendingAction.FOLDER, id, parent)
                        state.begin(mapping, item)
                        client.createFolder(id, parent, name)
                        state.finish(mapping, item)
                        id
                    }
                }
            }
            parent
        }
    }
}
