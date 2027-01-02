package com.godrivesync.drive.sync

import com.godrivesync.data.models.FolderMapping
import com.godrivesync.data.models.LocalVersion
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import kotlin.coroutines.CoroutineContext

/** Prefixo reservado às cópias divergentes preservadas pelo motor. Elas nunca originam uploads. */
internal const val PRESERVED_PREFIX = "go-drive-sync-conflict-"

/** Revalida cada componente abaixo da raiz para não seguir um link criado depois da comparação. */
internal fun FolderMapping.destination(relative: Path): Path {
    val root = Path.of(localFolderPath).normalize()
    require(root.isAbsolute && relative.root == null && relative.normalize() == relative &&
        relative.toString().isNotEmpty() && !relative.startsWith(".."))
    check(Files.isDirectory(root, NOFOLLOW_LINKS))
    var directory = root
    relative.parent?.forEach { component ->
        directory = directory.resolve(component)
        check(Files.notExists(directory, NOFOLLOW_LINKS) || Files.isDirectory(directory, NOFOLLOW_LINKS))
    }
    return root.resolve(relative)
}

/** Distingue ausência de falha de acesso. Um link ou diretório nunca equivale a um arquivo ausente. */
internal fun Path.version(): LocalVersion? = try {
    val attributes = Files.readAttributes(this, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    check(attributes.isRegularFile)
    LocalVersion(attributes.size(), Instant.ofEpochMilli(attributes.lastModifiedTime().toMillis()))
} catch (_: NoSuchFileException) {
    null
}

/** Calcula o resumo sequencialmente em IO para reconhecer uma publicação interrompida entre disco e H2. */
internal suspend fun Path.checksum(): String =
    Files.newInputStream(this, NOFOLLOW_LINKS).use { it.checksum(currentCoroutineContext()) }

/** Confere os mesmos bytes no disco ou na leitura de recuperação do Drive sem carregar tudo em memória. */
internal fun InputStream.checksum(context: CoroutineContext): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        context.ensureActive()
        val length = read(buffer)
        if (length == -1) break
        digest.update(buffer, 0, length)
    }
    return HexFormat.of().formatHex(digest.digest())
}

/**
 * Preserva uma versão editada no próprio diretório antes de liberar o caminho gerenciado.
 * O nome exclusivo evita substituir outro arquivo e mantém a extensão para abrir a cópia.
 */
internal fun Path.preserve() {
    val backup = Files.createTempFile(parent, PRESERVED_PREFIX, "-" + fileName.toString().takeLast(60))
    try {
        Files.move(this, backup, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    } catch (failure: Exception) {
        Files.deleteIfExists(backup)
        throw failure
    }
}
