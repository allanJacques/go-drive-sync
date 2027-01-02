package com.godrivesync.drive.sync

import com.godrivesync.data.models.FileBinding
import com.godrivesync.data.models.FolderMapping
import com.godrivesync.data.models.LocalVersion
import com.godrivesync.drive.api.DriveExportFailure
import com.godrivesync.drive.api.DriveFileSummary
import java.nio.file.Path

/** Resultado de uma comparação completa. [mapping] guarda as raízes e a direção observadas na leitura. */
data class SyncPlan(val mapping: FolderMapping, val operations: List<SyncOperation>)

/** Situações em que decidir por uma transferência ou exclusão poderia perder conteúdo. */
enum class SyncConflict {
    BOTH_CHANGED, AMBIGUOUS_PATH, REMOTE_MISSING, INCOMPLETE_METADATA, SAME_TIME_DIFFERENT_SIZE
}

/**
 * Decisão para um [path] relativo à raiz do plano. A hierarquia fechada permite ao executor
 * tratar todos os casos com um when exaustivo. A fotografia [remote] permite revalidar o ID e a versão.
 */
sealed class SyncOperation(val path: Path, open val remote: DriveFileSummary? = null) {
    /** Traz o binário de [remote]. [local] é a versão observada no destino ou null para um arquivo novo. */
    class Download(
        path: Path, override val remote: DriveFileSummary, val local: LocalVersion?, val previous: FileBinding?,
    ) : SyncOperation(path, remote)

    /**
     * Envia [local]. [remote] null exige criação com novo ID. [parentFolderId] null indica que a subpasta
     * relativa ainda terá que ser criada no Drive antes do envio.
     */
    class Upload(
        path: Path, val local: LocalVersion, override val remote: DriveFileSummary?, val parentFolderId: String?,
        val previous: FileBinding?,
    ) : SyncOperation(path, remote)

    /** O binário sumiu localmente e o ID e a versão remotos de [previous] continuam confirmados. */
    class RemoveRemote(val previous: FileBinding, override val remote: DriveFileSummary) :
        SyncOperation(previous.relativePath, remote)

    /**
     * Gera uma saída de [remote]. Só [previous] autoriza substituir uma cópia existente no destino.
     * [preserveLocal] sinaliza uma alteração local que precisa ser preservada antes da substituição.
     */
    class Export(
        path: Path, override val remote: DriveFileSummary, val mimeType: String, val previous: FileBinding?,
        val preserveLocal: Boolean, val local: LocalVersion?,
    ) : SyncOperation(path, remote)

    /**
     * Desmarcar libera somente a saída de [previous], após confirmar a remoção ou ausência no disco.
     * [preserveLocal] impede descartar conteúdo divergente que passou a ocupar o mesmo caminho.
     */
    class RemoveExport(
        val previous: FileBinding, val preserveLocal: Boolean, override val remote: DriveFileSummary, val local: LocalVersion?,
    ) : SyncOperation(previous.relativePath, remote)

    /** Falha por original e formato para o histórico. A seleção continua pendente, sem avançar a versão. */
    class Unavailable(path: Path, override val remote: DriveFileSummary, val mimeType: String) : SyncOperation(path, remote) {
        /** Mesmo motivo usado por FileHandler quando o catálogo recusa esta conversão. */
        val reason = DriveExportFailure.EXPORT_FORMAT_UNSUPPORTED
    }

    /** A consulta falhou. Ainda não há evidência de que a conversão deixou de ser aceita. */
    class CatalogFailure(
        path: Path, override val remote: DriveFileSummary, val mimeType: String, val statusCode: Int?,
    ) : SyncOperation(path, remote)

    /** A reconciliação não confirmou este efeito. Mantém o caminho reservado até uma nova tentativa. */
    class RecoveryFailure(path: Path, val driveFileId: String, val mimeType: String?) : SyncOperation(path)

    /** Nenhuma transferência necessária. O executor pode confirmar [binding] inclusive no primeiro encontro. */
    class UpToDate(val binding: FileBinding, override val remote: DriveFileSummary) : SyncOperation(binding.relativePath, remote)

    /** Suspende a decisão para a política de conflitos, preservando o ID quando há um item remoto. */
    class Conflict(
        path: Path, val reason: SyncConflict, override val remote: DriveFileSummary? = null, val mimeType: String? = null,
    ) : SyncOperation(path, remote)
}
