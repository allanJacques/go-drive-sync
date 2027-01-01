package com.godrivesync.drive.sync

import com.godrivesync.data.models.SyncDirection
import com.godrivesync.drive.api.GoogleDocumentType
import java.nio.file.Path

/**
 * Regras para comparar os arquivos de um mapeamento ativo, sem acessar o disco ou o Drive.
 * [direction] vem do vínculo e [selectedFormats] reúne os MIME escolhidos por tipo de documento.
 * Cabe ao motor conferir versões, conflitos e disponibilidade da conversão antes de transferir.
 */
class SyncDirectionPolicy(
    private val direction: SyncDirection,
    private val selectedFormats: Map<GoogleDocumentType, Set<String>>,
) {
    /**
     * Ambas as direções trazem documentos do Drive. Só a ausência de preferência usa Office.
     * Um conjunto vazio indica que o usuário desmarcou todos os formatos daquele [type].
     */
    fun exportFormatsFor(type: GoogleDocumentType): Set<String> =
        selectedFormats[type] ?: setOf(type.officeMimeType)

    /**
     * Indica se a mudança de um binário em [localPath] pode gerar upload ou exclusão no Drive.
     * [exportedPaths] é o conjunto de caminhos absolutos normalizados vinculados a originais
     * desta conta e mapeamento, inclusive saídas desmarcadas ainda sob gestão do aplicativo.
     * A consulta por caminho preserva arquivos independentes com a mesma extensão de uma cópia.
     */
    fun allowsDriveChange(localPath: Path, exportedPaths: Set<Path>): Boolean =
        direction == SyncDirection.BIDIRECTIONAL && localPath.toAbsolutePath().normalize() !in exportedPaths
}
