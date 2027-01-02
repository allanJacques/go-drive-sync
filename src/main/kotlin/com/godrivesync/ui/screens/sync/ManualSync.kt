package com.godrivesync.ui.screens.sync

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.godrivesync.data.models.SavedAccount
import com.godrivesync.drive.sync.SyncEngine
import com.godrivesync.drive.sync.SyncPhase
import com.godrivesync.drive.sync.SyncProgress
import kotlinx.coroutines.*

/**
 * Coordena o comando da janela. A tarefa vive no [scope] da aplicação e continua ao trocar de tela.
 * [engineFor] só constrói o cliente da conta solicitada e não inicia rede na thread gráfica.
 */
class ManualSync(private val scope: CoroutineScope, private val engineFor: (SavedAccount) -> SyncEngine) {
    /** O Compose observa a troca da fotografia e o fim da tarefa, inclusive após cancelamento. */
    var progress by mutableStateOf(SyncProgress())
        private set
    var busy by mutableStateOf(false)
        private set

    /** Identifica o vínculo em execução para bloquear alterações concorrentes apenas nesse cartão. */
    var mappingId by mutableStateOf<Int?>(null)
        private set
    private var owner: Int? = null
    private var task: Job? = null

    /** Evita cliques duplicados e limita a rodada ao cartão acionado. Chamado na thread gráfica. */
    fun start(account: SavedAccount, id: Int) {
        if (busy) return
        busy = true
        owner = account.id
        mappingId = id
        progress = SyncProgress(SyncPhase.COMPARING)
        task = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val engine = engineFor(account)
                // A coleta atualiza a interface enquanto o motor executa em IO. O filho termina
                // junto com esta rodada, como um listener Swing removido ao encerrar a tarefa.
                coroutineScope {
                    val observer = launch {
                        engine.progress.collect { if (it.phase != SyncPhase.IDLE) progress = it }
                    }
                    try {
                        progress = engine.synchronize(id)
                    } finally {
                        observer.cancel()
                    }
                }
            } catch (cancelled: CancellationException) {
                progress = progress.copy(phase = SyncPhase.CANCELLED)
                throw cancelled
            } catch (_: Exception) {
                progress = progress.copy(phase = SyncPhase.FAILED)
            } finally {
                busy = false
                mappingId = null
                if (owner == null) progress = SyncProgress()
            }
        }
    }

    /** Solicita cancelamento cooperativo. O botão só volta a ficar disponível após a limpeza. */
    fun cancel() {
        task?.cancel()
    }

    /** Ao remover a conta, cancela requisições futuras e oculta o resultado vinculado a ela. */
    fun retainAccounts(ids: Set<Int>) {
        if (owner != null && owner !in ids) {
            owner = null
            cancel()
            progress = SyncProgress()
        }
    }
}
