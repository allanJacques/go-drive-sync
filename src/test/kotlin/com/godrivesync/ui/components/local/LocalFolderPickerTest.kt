package com.godrivesync.ui.components.local

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/**
 * Verifica as funções puras que conversam com o caminho do formulário sem abrir
 * janela nem exigir ambiente gráfico.
 */
class LocalFolderPickerTest {
    /** Só um diretório existente vira pasta inicial; arquivo, vazio e ausente são ignorados. */
    @Test
    fun `caminho inicial usa apenas diretorio existente`() {
        val root = Files.createTempDirectory("local-picker").toFile()
        try {
            val folder = File(root, "projetos").apply { mkdirs() }
            assertEquals(folder.absoluteFile, initialDirectory("  ${folder.path}  "))
            assertNull(initialDirectory(""))
            assertNull(initialDirectory(null))
            assertNull(initialDirectory(File(root, "ausente").path))
            val file = File(root, "arquivo.txt").apply { writeText("conteúdo") }
            assertNull(initialDirectory(file.path))
        } finally {
            root.deleteRecursively()
        }
    }

    /** O retorno do diálogo é absoluto e normalizado, por exemplo para remover ".." do caminho. */
    @Test
    fun `caminho absoluto normaliza sem exigir existencia`() {
        val root = Files.createTempDirectory("local-picker").toFile()
        try {
            val nested = File(root, "a/../b")
            val result = absoluteFolderPath(nested)
            assertEquals(File(root, "b").toPath().toAbsolutePath().normalize().toString(), result)
            assertTrue(Path.of(result).isAbsolute)
        } finally {
            root.deleteRecursively()
        }
    }
}
