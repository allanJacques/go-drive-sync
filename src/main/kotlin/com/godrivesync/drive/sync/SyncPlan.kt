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
 * tratar todos os casos com um when exaustivo. Criar uma operação jamais altera arquivos ou o H2.
 */
sealed class SyncOperation(val path: Path) {
    /** Traz o binário de [remote]. [local] é a versão observada no destino ou null para um arquivo novo. */
    class Download(path: Path, val remote: DriveFileSummary, val local: LocalVersion?) : SyncOperation(path)

    /**
     * Envia [local]. [remote] null exige criação com novo ID. [parentFolderId] null indica que a subpasta
     * relativa ainda terá que ser criada no Drive antes do envio.
     */
    class Upload(
        path: Path, val local: LocalVersion, val remote: DriveFileSummary?, val parentFolderId: String?,
    ) : SyncOperation(path)

    /** O binário sumiu localmente e o ID e a versão remotos de [previous] continuam confirmados. */
    class RemoveRemote(val previous: FileBinding) : SyncOperation(previous.relativePath)

    /**
     * Gera uma saída de [remote]. Só [previous] autoriza substituir uma cópia existente no destino.
     * [preserveLocal] sinaliza uma alteração local que precisa ser preservada antes da substituição.
     */
    class Export(
        path: Path, val remote: DriveFileSummary, val mimeType: String, val previous: FileBinding?,
        val preserveLocal: Boolean,
    ) : SyncOperation(path)

    /**
     * Desmarcar libera somente a saída de [previous], após confirmar a remoção ou ausência no disco.
     * [preserveLocal] impede descartar conteúdo divergente que passou a ocupar o mesmo caminho.
     */
    class RemoveExport(val previous: FileBinding, val preserveLocal: Boolean) : SyncOperation(previous.relativePath)

    /** Falha por original e formato para o histórico. A seleção continua pendente, sem avançar a versão. */
    class Unavailable(path: Path, val remote: DriveFileSummary, val mimeType: String) : SyncOperation(path) {
        /** Mesmo motivo usado por FileHandler quando o catálogo recusa esta conversão. */
        val reason = DriveExportFailure.EXPORT_FORMAT_UNSUPPORTED
    }

    /** Nenhuma transferência necessária. O executor pode confirmar [binding] inclusive no primeiro encontro. */
    class UpToDate(val binding: FileBinding) : SyncOperation(binding.relativePath)

    /** Suspende a decisão para a política de conflitos, preservando o ID quando há um item remoto. */
    class Conflict(path: Path, val reason: SyncConflict, val remote: DriveFileSummary? = null) : SyncOperation(path)
}
