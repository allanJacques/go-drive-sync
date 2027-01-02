package com.godrivesync.data.db.repositories

import com.godrivesync.data.models.FileBinding
import com.godrivesync.data.models.LocalVersion
import com.godrivesync.data.models.SyncDirection
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.junit.Test
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDateTime
import kotlin.test.*

/** Exercita o inventário confirmado em arquivos H2 temporários, inclusive entre aberturas do banco. */
class SyncStateRepositoryTest : RepositoryTestSupport() {
    /** Relógios distintos verificam que um download não precisa alterar a data local para a data remota. */
    private val binary = FileBinding("bin", Path.of("sub", "a.pdf"), Instant.ofEpochMilli(1234),
        LocalVersion(5_000_000_000L, Instant.ofEpochMilli(5678)))

    /** Mesmo nome em outra pasta. A associação ao original e ao MIME define a propriedade da cópia. */
    private val pdf = binary.copy(driveFileId = "doc", relativePath = Path.of("a.pdf"), exportMimeType = "application/pdf")

    /** Cada saída avança separadamente e permanece disponível após limpeza do histórico e reinício. */
    @Test
    fun preservesVersionsAndScopesAfterRestart() {
        val csv = pdf.copy(relativePath = Path.of("a.csv"), exportMimeType = "text/csv")
        val changed = csv.copy(remoteModifiedTime = csv.remoteModifiedTime.plusSeconds(1))
        withDatabase { db ->
            val accounts = AccountRepository(db)
            val mappings = MappingRepository(db)
            val accountId = accounts.save(account()).id!!
            val first = mappings.save(mapping(accountId))
            val second = mappings.save(mapping(accountId))
            val other = mappings.save(mapping(accounts.save(account("outro@example.invalid")).id!!))
            val state = SyncStateRepository(db)
            for (file in listOf(binary, pdf, csv, changed, changed)) state.confirm(first, file)
            state.confirm(second, csv)
            state.confirm(other, pdf)
            assertFalse(state.forget(first, csv))
            assertFailsWith<IllegalArgumentException> { state.bindings(first.copy(accountId = other.accountId)) }
            val history = HistoryRepository(db)
            history.insert(entry(accountId, first.id))
            assertEquals(1, history.deleteOlderThan(LocalDateTime.of(2099, 1, 1, 0, 0)))
        }
        withDatabase { db ->
            val state = SyncStateRepository(db)
            val accounts = AccountRepository(db)
            val mappings = MappingRepository(db)
            val firstId = accounts.findAll().single { it.email == account().email }.id!!
            val (first, second) = mappings.findByAccountId(firstId)
            assertEquals(setOf(binary, pdf, changed), state.bindings(first).toSet())
            assertEquals(listOf(csv), state.bindings(second))
            assertTrue(state.forget(first, changed))
            assertFalse(state.forget(first, changed))
            assertEquals(setOf(binary, pdf), state.bindings(first).toSet())
            mappings.removeKeepingHistory(firstId, first.id!!)
            assertTrue(accounts.deleteWithRelatedData(firstId))
            val other = mappings.findByAccountId(accounts.findAll().single().id!!).single()
            assertEquals(listOf(pdf), state.bindings(other))
        }
    }

    /** Impede apropriação de caminho entre tabelas e entre dois originais, inclusive em atualização. */
    @Test
    fun enforcesExclusivePathsAndRollsBackFailedUpdates() = withDatabase { db ->
        val mapping = MappingRepository(db).save(mapping(AccountRepository(db).save(account()).id!!))
        val state = SyncStateRepository(db)
        val second = pdf.copy(driveFileId = "doc2", relativePath = Path.of("outro.pdf"))
        listOf(binary, pdf, second).forEach { state.confirm(mapping, it) }
        assertFailsWith<IllegalArgumentException> { state.confirm(mapping, pdf.copy(relativePath = binary.relativePath)) }
        assertFailsWith<IllegalArgumentException> { state.confirm(mapping, binary.copy(relativePath = pdf.relativePath)) }
        assertFailsWith<ExposedSQLException> { state.confirm(mapping, second.copy(relativePath = pdf.relativePath)) }
        assertEquals(setOf(binary, pdf, second), state.bindings(mapping).toSet())
        for (path in listOf(Path.of(""), Path.of("..", "fora"), Path.of("a", "..", "b"), temporaryFolder.root.toPath())) {
            assertFailsWith<IllegalArgumentException> { binary.copy(relativePath = path) }
        }
    }

    /** A troca de qualquer raiz invalida operações antigas. Alterar apenas nome, direção ou pausa preserva as linhas. */
    @Test
    fun resetsOnlyWhenRootsChange() = withDatabase { db ->
        val mappings = MappingRepository(db)
        val first = mappings.save(mapping(AccountRepository(db).save(account()).id!!))
        val state = SyncStateRepository(db)
        state.confirm(first, binary)
        state.confirm(first, pdf)
        val id = first.id!!
        mappings.setEnabled(id, false)
        val renamed = mappings.updateFolders(first.accountId, id, first.driveFolderId, "Casa",
            first.localFolderPath, SyncDirection.DOWNLOAD_ONLY)
        assertEquals(setOf(binary, pdf), state.bindings(renamed).toSet())
        val moved = mappings.updateFolders(first.accountId, id, "pasta-nova", "Outra", first.localFolderPath)
        assertTrue(state.bindings(moved).isEmpty())
        assertFailsWith<IllegalArgumentException> { state.confirm(first, binary) }
        state.confirm(moved, binary)
        state.confirm(moved, pdf)
        val localChange = moved.copy(localFolderPath = "/tmp/outra")
        assertTrue(mappings.update(localChange))
        assertTrue(state.bindings(localChange).isEmpty())
        assertFailsWith<IllegalArgumentException> { state.forget(moved, binary) }
    }
}
