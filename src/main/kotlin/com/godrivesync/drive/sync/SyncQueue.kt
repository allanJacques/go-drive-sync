package com.godrivesync.drive.sync

import com.godrivesync.data.models.FolderMapping
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Limite compartilhável entre contas. A fila usa no máximo [parallelism] consumidores, mesmo com
 * milhares de arquivos. A mesma conta nunca compara enquanto outra rodada dela ainda grava.
 */
class SyncConcurrency(internal val parallelism: Int = 3) {
    init { require(parallelism > 0) }

    /** A permissão acompanha a operação suspensa, inclusive durante uma espera de rede. */
    internal val permits = Semaphore(parallelism)

    /** Travas em comum entre motores, inclusive quando uma janela é recriada no mesmo processo. */
    internal companion object {
        /** Instância usada pelo aplicativo. Nos testes é possível escolher outro limite. */
        val default = SyncConcurrency()
        /** Uma rodada por conta. Os valores não armazenam arquivos nem tokens. */
        val accounts = ConcurrentHashMap<Int, Mutex>()
        /** Faixas fixas limitam a memória. Uma colisão apenas adia um destino independente. */
        private val paths = Array(1021) { Mutex() }

        /** Normaliza antes de escolher a trava para proteger raízes sobrepostas em contas distintas. */
        fun destination(path: Path): Mutex = paths[Math.floorMod(path.normalize().hashCode(), paths.size)]
    }
}

/** Coordena uma rodada por motor. Os planos são imutáveis durante a distribuição dos itens. */
internal class SyncQueue(private val limits: SyncConcurrency) {
    /** Estado atual para quem chega depois e sequência de conclusões para observadores ativos. */
    val progress = MutableStateFlow(SyncProgress())
    val events = MutableSharedFlow<SyncEvent>()

    /** Mantém recuperação, comparação e execução sob a mesma exclusão por conta. Propaga cancelamento. */
    suspend fun run(accountId: Int, executor: SyncExecutor, prepare: suspend () -> List<SyncPlan>): SyncProgress =
        withContext(Dispatchers.IO) {
            SyncConcurrency.accounts.computeIfAbsent(accountId) { Mutex() }.withLock {
                progress.value = SyncProgress(SyncPhase.COMPARING)
                try {
                    val items = prepare().flatMap { plan -> plan.operations.map { plan.mapping to it } }
                    progress.value = SyncProgress(SyncPhase.RUNNING, items.size)
                    consume(items, executor)
                    progress.update { it.copy(phase = SyncPhase.COMPLETED) }
                    progress.value
                } catch (cancelled: CancellationException) {
                    progress.update { it.copy(phase = SyncPhase.CANCELLED) }
                    throw cancelled
                } catch (failure: Exception) {
                    progress.update { it.copy(phase = SyncPhase.FAILED) }
                    throw failure
                }
            }
        }

    /** O índice atômico reserva cada item uma única vez. A corrotina pai aguarda todos os filhos. */
    private suspend fun consume(items: List<Pair<FolderMapping, SyncOperation>>, executor: SyncExecutor) = coroutineScope {
        val next = AtomicInteger()
        List(minOf(limits.parallelism, items.size)) {
            async {
                while (true) {
                    ensureActive()
                    val (mapping, operation) = items.getOrNull(next.getAndIncrement()) ?: break
                    val target = Path.of(mapping.localFolderPath).resolve(operation.path)
                    val result = SyncConcurrency.destination(target).withLock {
                        limits.permits.withPermit { executor.execute(mapping, operation) }.copy(timestamp = Instant.now())
                    }
                    // StateFlow pode agrupar quadros. SharedFlow mantém um evento por item para
                    // quem precisa observar até conclusões ocorridas entre duas recomposições.
                    progress.update { it.record(result) }
                    events.emit(result)
                }
            }
        }.awaitAll()
        Unit
    }
}
