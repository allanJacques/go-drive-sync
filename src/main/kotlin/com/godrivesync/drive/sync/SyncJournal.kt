package com.godrivesync.drive.sync

import com.godrivesync.data.db.repositories.SyncStateRepository
import com.godrivesync.data.models.*
import com.godrivesync.drive.api.DriveApiClient
import com.godrivesync.drive.api.DriveItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path

/**
 * Reconcilia as janelas entre uma gravação externa e o commit no H2. A recuperação só observa
 * efeitos passados. Toda nova alteração depende do plano feito com a direção e seleção atuais.
 */
internal class SyncJournal(private val client: DriveApiClient, private val state: SyncStateRepository) {
    /** Preenchidas antes de iniciar os consumidores e apenas consultadas durante a execução. */
    private val reservations = mutableMapOf<Pair<Int?, Path>, PendingSync>()

    /** Procura o ID reservado antes de uma tentativa anterior, inclusive após fechar o aplicativo. */
    fun reservation(mapping: FolderMapping, path: Path): PendingSync? = reservations[mapping.id to path]

    /**
     * Reconcilia cada intenção sem manter uma transação durante a rede. Uma falha de consulta
     * reserva apenas o caminho incerto. Os demais arquivos continuam disponíveis para a rodada.
     */
    suspend fun recover(mapping: FolderMapping): List<SyncOperation.RecoveryFailure> = buildList {
        for (item in state.pending(mapping)) {
            currentCoroutineContext().ensureActive()
            try {
                val path = mapping.destination(item.path)
                SyncConcurrency.destination(path).withLock {
                    when (item.action) {
                        PendingAction.PUBLISH -> recoverPublication(mapping, item, path)
                        PendingAction.TRASH -> {
                            val remote = checkNotNull(client.inspectFile(item.id))
                            val previous = state.bindingAt(mapping, item.path)
                            check(previous?.driveFileId == item.id && previous.remoteModifiedTime == item.remoteTime)
                            state.finish(mapping, item, removed = previous.takeIf { remote.trashed })
                        }
                        else -> recoverUpload(mapping, item, client.inspectFile(item.id))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                add(SyncOperation.RecoveryFailure(item.path, item.id, item.exportMime))
            }
        }
    }

    /** Uma cópia nova alterada antes da retomada não pode virar um upload por falta do vínculo. */
    private suspend fun recoverPublication(mapping: FolderMapping, item: PendingSync, path: Path) {
        val current = path.version()
        val published = current != null && current == item.local && path.checksum() == item.sha256
        if (published) {
            state.finish(mapping, item, FileBinding(item.id, item.path, checkNotNull(item.remoteTime),
                checkNotNull(current), item.exportMime))
        } else {
            // Sem troca atômica, a ausência ou o vínculo antigo permitem refazer a comparação.
            // Com um arquivo inesperado no lugar de uma primeira exportação, preserve a reserva.
            check(current == null || item.exportMime == null || state.bindingAt(mapping, item.path) != null)
            state.finish(mapping, item)
        }
    }

    /**
     * Se a resposta se perdeu, o ID, o pai e o conteúdo identificam a gravação. Um ID de criação
     * ainda ausente continua reservado. Repetir a criação com esse ID não cria um homônimo.
     */
    private suspend fun recoverUpload(mapping: FolderMapping, item: PendingSync, remote: DriveItem?) {
        if (remote == null) {
            check(item.action != PendingAction.UPDATE)
            reservations[mapping.id to item.path] = item
            return
        }
        val file = remote.file
        check(!remote.trashed && file.name == item.path.fileName.toString() && item.parentId in file.parents)
        when {
            item.action == PendingAction.FOLDER -> {
                check(file.isFolder)
                state.finish(mapping, item)
            }
            !file.isGoogleNative && file.size == item.local?.size && item.sha256 == digest(remote) -> {
                state.finish(mapping, item, FileBinding(item.id, item.path, checkNotNull(file.modifiedTime),
                    checkNotNull(item.local)))
            }
            // Uma atualização recusada antes de escrever ainda tem a versão remota conhecida.
            item.action == PendingAction.UPDATE && file.modifiedTime == item.remoteTime -> state.finish(mapping, item)
            else -> error("A versão enviada ainda não pôde ser confirmada.")
        }
    }

    /**
     * O Drive pode omitir o checksum. Nesse caso raro de resposta perdida, lê o conteúdo pelo ID
     * reservado e confere novamente a versão antes de assumir que a transferência foi aceita.
     */
    private suspend fun digest(remote: DriveItem): String {
        remote.sha256?.let { return it }
        val context = currentCoroutineContext()
        lateinit var hash: String
        client.readBinaryFile(remote.file.id) { input, _ -> hash = input.checksum(context) }
        check(client.inspectFile(remote.file.id) == remote)
        return hash
    }
}
