package com.godrivesync.drive.sync

import com.godrivesync.data.models.SyncDirection
import com.godrivesync.drive.api.GoogleDocumentType
import org.junit.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Confere as regras de direção sem depender do catálogo de uma conta ou de acesso ao disco. */
class SyncDirectionPolicyTest {
    /** Distingue formatos marcados, grupo vazio e preferência ausente nas duas direções. */
    @Test
    fun `cada tipo tem selecao independente da direcao do mapeamento`() {
        val docs = setOf("application/pdf", "application/epub+zip")
        val choices = mapOf(GoogleDocumentType.DOCS to docs, GoogleDocumentType.SHEETS to emptySet())
        for (direction in SyncDirection.entries) {
            val policy = SyncDirectionPolicy(direction, choices)
            assertEquals(docs, policy.exportFormatsFor(GoogleDocumentType.DOCS))
            assertEquals(emptySet(), policy.exportFormatsFor(GoogleDocumentType.SHEETS))
            assertEquals(setOf(GoogleDocumentType.SLIDES.officeMimeType), policy.exportFormatsFor(GoogleDocumentType.SLIDES))
        }
    }

    /** Mesmo ausente ou desmarcada, uma saída ainda vinculada não autoriza excluir o original remoto. */
    @Test
    fun `mudanca em caminho gerenciado fica no computador`() {
        val policy = SyncDirectionPolicy(SyncDirection.BIDIRECTIONAL, mapOf(GoogleDocumentType.DOCS to emptySet()))
        val copy = Path.of("documentos", "manual.pdf").toAbsolutePath()
        assertFalse(policy.allowsDriveChange(Path.of("documentos", ".", "manual.pdf"), setOf(copy)))
    }
}
