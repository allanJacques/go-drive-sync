package com.godrivesync.drive.sync

import com.godrivesync.drive.api.DriveApiClient
import com.godrivesync.drive.api.DriveExportCatalog
import com.godrivesync.drive.api.DriveExportException
import com.godrivesync.drive.api.DriveExportFailure
import com.godrivesync.drive.api.DriveExportFormat
import com.godrivesync.drive.api.DriveExportStage
import com.godrivesync.drive.api.GoogleDocumentType
import com.godrivesync.drive.auth.CredentialException
import com.godrivesync.drive.auth.CredentialFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.coroutines.CoroutineContext

/** Convenção compartilhada com a varredura para evitar o envio de um download ainda parcial. */
internal const val TRANSFER_TEMP_PREFIX = ".go-drive-sync-"
internal const val TRANSFER_TEMP_SUFFIX = ".part"

/**
 * Transfere arquivos binários e exporta documentos nativos com o [client] da conta. Cada chamada guarda seu progresso e
 * temporário separadamente. [waitBeforeRetry] recebe a espera em milissegundos e permite
 * exercitar o backoff nos testes. A decisão de qual versão sincronizar cabe ao chamador.
 */
class FileHandler internal constructor(
    private val client: DriveApiClient,
    private val waitBeforeRetry: suspend (Long) -> Unit,
) {
    /** Usa uma espera suspensa e cancelável entre tentativas, liberando a thread. */
    constructor(client: DriveApiClient) : this(client, { delay(it) })

    /**
     * Cria na pasta [parentFolderId] um item com o nome e o conteúdo de [localPath].
     * [onProgress] roda em IO e recebe bytes confirmados e total. O retorno traz o ID remoto.
     * Uma interrupção depois de o Drive aceitar o arquivo pode deixar o resultado indeterminado.
     */
    suspend fun uploadFile(
        localPath: Path,
        parentFolderId: String,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit,
    ): String = send(localPath, parentFolderId, null, null, onProgress)

    /** Envia a versão local para o ID reservado ou atualiza o ID existente, preservando o envio em blocos. */
    internal suspend fun send(
        localPath: Path, parentFolderId: String, reservedId: String?, updateId: String?,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): String {
        require(parentFolderId.isNotBlank()) { "Informe o ID da pasta do Drive." }
        return withContext(Dispatchers.IO) {
            require(Files.isRegularFile(localPath) && Files.isReadable(localPath)) {
                "Escolha um arquivo local regular com permissão de leitura."
            }
            val mime = Files.probeContentType(localPath) ?: "application/octet-stream"
            // Mede e lê pelo mesmo descritor. O use libera o arquivo inclusive após cancelamento entre blocos.
            Files.newByteChannel(localPath).use { channel ->
                val total = channel.size()
                onProgress(0, total)
                val id = client.writeFile(localPath.fileName.toString(), parentFolderId, mime,
                    Channels.newInputStream(channel), total, reservedId, updateId) { confirmed -> onProgress(confirmed, total) }
                if (total > 0) onProgress(total, total)
                id
            }
        }
    }

    /**
     * Baixa [fileId] para [destinationPath], criando diretórios pais ausentes. [onProgress] roda
     * em IO e recebe os bytes gravados na tentativa e o total conhecido (null se indisponível).
     * Começa em zero, inclusive para arquivos vazios. O retorno normal confirma a troca do destino.
     * Cancelar ou falhar antes da troca descarta a cópia parcial. Uma troca já concluída é definitiva.
     */
    suspend fun downloadFile(
        fileId: String,
        destinationPath: Path,
        onProgress: (bytesWritten: Long, totalBytes: Long?) -> Unit,
    ) {
        require(fileId.isNotBlank()) { "Informe o ID do arquivo do Drive." }
        publishFile(destinationPath, onProgress) { consume -> client.readBinaryFile(fileId, consume) }
    }

    /**
     * Exporta [fileId] do tipo nativo [mimeType] para [exportMimeType], usando Office por padrão.
     * [destinationPath] é o nome-base, com ou sem a extensão escolhida. Retorna o caminho absoluto
     * publicado. Um [catalog] consultado no ciclo atual pode ser reutilizado entre arquivos da
     * mesma conta. Se omitido, consulta a API antes de exportar. Uma recusa de formato gera
     * [DriveExportException] mesmo quando a verificação prévia dispensa o pedido de mídia.
     */
    suspend fun exportFile(
        fileId: String,
        mimeType: String,
        destinationPath: Path,
        exportMimeType: String = GoogleDocumentType.fromMimeType(mimeType).officeMimeType,
        catalog: DriveExportCatalog? = null,
    ): Path {
        require(fileId.isNotBlank()) { "Informe o ID do arquivo do Drive." }
        require(exportMimeType.isNotBlank()) { "Informe o formato de exportação." }
        val type = GoogleDocumentType.fromMimeType(mimeType)
        val name = destinationPath.fileName?.toString()
        require(!name.isNullOrBlank() && name != "." && name != "..") { "Informe um nome de arquivo para a exportação." }
        val current = catalog ?: client.listExportFormats()
        require(current.accountId == client.accountId) { "O catálogo de exportação pertence a outra conta." }
        val format = current.formatsFor(type).find { it.mimeType == exportMimeType }
            ?: throw DriveExportException(DriveExportFailure.EXPORT_FORMAT_UNSUPPORTED, mimeType, exportMimeType,
                DriveExportStage.CATALOG)
        val target = format.destination(destinationPath)
        return publishFile(target, { _, _ -> }) { consume -> client.readExportedFile(fileId, type, format, consume) }
    }

    /**
     * Usa o caminho exato já reservado pelo planejador e o formato verificado no catálogo da rodada.
     * [beforeMove] recebe o temporário completo, ainda antes da publicação, para validar o destino.
     */
    internal suspend fun receive(
        destination: Path, id: String, sourceMime: String, exportMime: String?, beforeMove: suspend (Path) -> Unit,
    ) = publishFile(destination, { _, _ -> }, beforeMove) { consume ->
        if (exportMime == null) client.readBinaryFile(id, consume)
        else client.readExportedFile(id, GoogleDocumentType.fromMimeType(sourceMime), DriveExportFormat(exportMime), consume)
    }

    /** Prepara a pasta e publica o temporário só após [read] concluir a transferência inteira em IO. */
    private suspend fun publishFile(
        destinationPath: Path,
        onProgress: (Long, Long?) -> Unit,
        beforeMove: suspend (Path) -> Unit = {},
        read: suspend ((InputStream, Long?) -> Unit) -> Unit,
    ): Path {
        val destination = destinationPath.toAbsolutePath()
        val parent = requireNotNull(destination.parent) { "Informe um caminho de arquivo para o download." }
        return withContext(Dispatchers.IO) {
            Files.createDirectories(parent)
            // O temporário no mesmo diretório permite publicar o arquivo inteiro em uma operação do SO.
            val temporary = Files.createTempFile(parent, TRANSFER_TEMP_PREFIX, TRANSFER_TEMP_SUFFIX)
            try {
                downloadToTemporary(temporary, onProgress, read)
                currentCoroutineContext().ensureActive()
                // A fila revalida a versão e registra a intenção antes da troca atômica.
                beforeMove(temporary)
                Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }

    /** Repete somente falhas transitórias. [read] reabre o stream em cada tentativa e a cópia recomeça do zero. */
    private suspend fun downloadToTemporary(
        temporary: Path,
        onProgress: (Long, Long?) -> Unit,
        read: suspend ((InputStream, Long?) -> Unit) -> Unit,
    ) {
        val context = currentCoroutineContext()
        var retryDelayMillis = 1_000L
        for (attempt in 1..3) {
            try {
                read { input, total ->
                    copyToTemporary(input, temporary, total, context, onProgress)
                }
                return
            } catch (failure: CredentialException) {
                val transient = failure.reason == CredentialFailure.TEMPORARY ||
                    failure.statusCode in setOf(408, 429, 500, 502, 503, 504)
                if (!transient || attempt == 3) throw failure
            }
            // As duas esperas são de 1 e 2 segundos. O cancelamento durante a espera impede novo HTTP.
            waitBeforeRetry(retryDelayMillis)
            retryDelayMillis *= 2
        }
    }

    /**
     * Copia em blocos com memória limitada. Isola erros de leitura da rede dos erros de escrita
     * e do callback. Confere o tamanho antes da publicação, inclusive para respostas truncadas.
     */
    private fun copyToTemporary(
        input: InputStream,
        temporary: Path,
        total: Long?,
        context: CoroutineContext,
        onProgress: (Long, Long?) -> Unit,
    ) {
        context.ensureActive()
        val buffer = ByteArray(64 * 1024)
        var written = 0L
        Files.newOutputStream(temporary).use { output ->
            onProgress(0L, total)
            while (true) {
                context.ensureActive()
                val count = try {
                    input.read(buffer)
                } catch (_: IOException) {
                    throw CredentialException(CredentialFailure.TEMPORARY, "A leitura do arquivo do Drive foi interrompida.")
                }
                if (count == -1) break
                if (total != null && count > total - written) throw sizeMismatch()
                output.write(buffer, 0, count)
                written += count
                onProgress(written, total)
            }
        }
        if (total != null && written != total) throw sizeMismatch()
    }

    /** Um fim prematuro ou excesso de bytes exige consultar novamente o tamanho e reiniciar a cópia. */
    private fun sizeMismatch(): CredentialException = CredentialException(CredentialFailure.TEMPORARY,
        "O conteúdo recebido não corresponde ao tamanho do arquivo no Drive.")
}
