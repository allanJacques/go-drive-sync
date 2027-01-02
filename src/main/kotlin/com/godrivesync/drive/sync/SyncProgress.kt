package com.godrivesync.drive.sync

import com.godrivesync.drive.api.DriveExportFailure
import com.godrivesync.drive.api.DriveExportStage
import com.godrivesync.drive.sync.SyncOperation.*
import java.time.Instant

/** Fase da rodada. Uma falha de leitura impede o planejamento, uma falha de arquivo entra nos contadores. */
enum class SyncPhase { IDLE, COMPARING, RUNNING, COMPLETED, FAILED, CANCELLED }

/** Resultado terminal de um item. Um conflito ou plano superado não autoriza alteração destrutiva. */
enum class SyncOutcome { SUCCESS, FAILED, SKIPPED }

/**
 * Resultado individual para a UI e o consumidor de histórico. [operation] identifica o caminho
 * relativo e o original, [driveFileId] também inclui IDs novos. [bytes] só conta transferências
 * concluídas. A mensagem é local e nunca contém o corpo de uma resposta HTTP.
 */
data class SyncEvent(
    val accountId: Int, val mappingId: Int, val operation: SyncOperation, val outcome: SyncOutcome,
    val driveFileId: String? = operation.remote?.id, val bytes: Long = 0,
    val message: String? = null, val reason: DriveExportFailure? = null,
    val stage: DriveExportStage? = null, val statusCode: Int? = null, val timestamp: Instant = Instant.now(),
) {
    /** Identifica o tipo do original independentemente da extensão do arquivo local. */
    val sourceMimeType: String? get() = operation.remote?.mimeType

    /** Mesmo formato usado para coordenar uma pendência com o planejamento da nova rodada. */
    val exportMimeType: String? get() = operation.outputMime
}

/** Identifica o formato em todas as etapas, inclusive antes da primeira publicação. */
internal val SyncOperation.outputMime: String?
    get() = when (this) {
        is Export -> mimeType
        is Unavailable -> mimeType
        is CatalogFailure -> mimeType
        is RecoveryFailure -> mimeType
        is RemoveExport -> previous.exportMimeType
        is UpToDate -> binding.exportMimeType
        is Conflict -> mimeType
        is Upload, is Download, is RemoveRemote -> null
    }

/** Fotografia imutável observada pelo Compose. A fração mede itens encerrados, inclusive falhas. */
data class SyncProgress(
    val phase: SyncPhase = SyncPhase.IDLE, val total: Int = 0, val completed: Int = 0,
    val failed: Int = 0, val skipped: Int = 0, val last: SyncEvent? = null,
) {
    /** Uma rodada vazia conclui sem divisão por zero. */
    val fraction: Float get() = if (total > 0) completed.toFloat() / total
        else if (phase == SyncPhase.COMPLETED) 1f else 0f

    /** Deriva o próximo valor em uma única atualização atômica, mesmo com conclusões simultâneas. */
    internal fun record(event: SyncEvent) = copy(
        completed = completed + 1, last = event,
        failed = failed + if (event.outcome == SyncOutcome.FAILED) 1 else 0,
        skipped = skipped + if (event.outcome == SyncOutcome.SKIPPED) 1 else 0,
    )
}
