package com.godrivesync.data.models

import java.nio.file.Path
import java.time.Instant

/** Tamanho em bytes e instante de modificação de um arquivo local, na precisão de milissegundos do Drive. */
data class LocalVersion(val size: Long, val modifiedTime: Instant)

/**
 * Última sincronização confirmada nos dois lados de um mapeamento. [driveFileId] identifica o original,
 * [relativePath] o destino dentro da pasta local e [exportMimeType] uma saída específica (null para binários).
 * [local] descreve o arquivo efetivamente gravado. Seu relógio pode diferir de [remoteModifiedTime] e
 * seu tamanho só representa também o tamanho remoto quando o conteúdo é binário.
 */
data class FileBinding(
    val driveFileId: String,
    val relativePath: Path,
    val remoteModifiedTime: Instant,
    val local: LocalVersion,
    val exportMimeType: String? = null,
) {
    init {
        require(driveFileId.isNotBlank() && (exportMimeType == null || exportMimeType.isNotBlank()))
        require(local.size >= 0)
        // Impede que um destino vindo do banco saia da raiz ou represente a própria pasta.
        require(relativePath.root == null && relativePath.toString().isNotEmpty() &&
            relativePath.normalize() == relativePath && !relativePath.startsWith("..")) {
            "O vínculo exige um caminho relativo normalizado dentro do mapeamento."
        }
    }
}

/** Efeitos cujo resultado pode ficar incerto entre a chamada externa e a confirmação no H2. */
internal enum class PendingAction { CREATE, UPDATE, FOLDER, TRASH, PUBLISH }

/**
 * Identidade e versão da operação iniciada. [parentId] protege criações na pasta prevista.
 * [sha256] permite verificar o conteúdo efetivo após interrupção sem inferir identidade pelo nome.
 */
internal data class PendingSync(
    val path: Path, val action: PendingAction, val id: String, val parentId: String? = null,
    val exportMime: String? = null, val remoteTime: Instant? = null, val local: LocalVersion? = null,
    val sha256: String? = null,
) {
    init {
        require(id.isNotBlank() && path.root == null && path.toString().isNotEmpty() &&
            path.normalize() == path && !path.startsWith(".."))
    }
}
