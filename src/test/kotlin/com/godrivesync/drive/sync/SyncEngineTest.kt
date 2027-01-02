package com.godrivesync.drive.sync

import com.godrivesync.data.db.repositories.AccountRepository
import com.godrivesync.data.db.repositories.HistoryRepository
import com.godrivesync.data.db.repositories.MappingRepository
import com.godrivesync.data.db.repositories.RepositoryTestSupport
import com.godrivesync.data.db.repositories.SyncStateRepository
import com.godrivesync.data.models.FileBinding
import com.godrivesync.data.models.LocalVersion
import com.godrivesync.data.models.SyncDirection
import com.godrivesync.drive.api.DriveExportCatalog
import com.godrivesync.drive.api.DriveExportFailure
import com.godrivesync.drive.api.DriveExportFormat
import com.godrivesync.drive.api.DriveFileSummary
import com.godrivesync.drive.api.GoogleDocumentType
import com.godrivesync.drive.api.GoogleDocumentType.*
import com.godrivesync.drive.sync.SyncOperation.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.test.*

/** Compara árvores simuladas do Drive contra arquivos reais e vínculos persistidos em H2 temporário. */
class SyncEngineTest : RepositoryTestSupport() {
    /** Data inteira em milissegundos, reproduzível tanto na API quanto no sistema de arquivos. */
    private val now = Instant.parse("2026-12-05T17:00:00Z")
    private val pdf = "application/pdf"
    private val csv = "text/csv"

    /** Metadados padrão para um binário de três bytes na pasta consultada. */
    private fun binary(name: String, id: String = name) = DriveFileSummary(id, name, pdf, 3, now)

    /** Uma pasta remota gera uma nova chamada, sem aparecer entre as transferências. */
    private fun folder(id: String, name: String) = DriveFileSummary(id, name, "application/vnd.google-apps.folder")

    /** O tamanho do original nativo é irrelevante para as cópias convertidas. */
    private fun document(id: String, name: String, type: GoogleDocumentType = DOCS) =
        DriveFileSummary(id, name, type.mimeType, modifiedTime = now)

    /** Grava um arquivo de teste e fixa sua data para comparar relógios sem esperas. */
    private fun write(path: Path, time: Instant = now, text: String = "abc"): LocalVersion {
        Files.createDirectories(path.parent)
        Files.writeString(path, text)
        Files.setLastModifiedTime(path, FileTime.from(time))
        return LocalVersion(Files.size(path), time)
    }

    /** Conta e raiz isoladas. Cada consulta é observável, inclusive a leitura do catálogo. */
    private inner class Scenario(db: Database) {
        val accounts = AccountRepository(db)
        val id = accounts.save(account()).id!!
        val mappings = MappingRepository(db)
        val state = SyncStateRepository(db)
        val root = temporaryFolder.newFolder().toPath()
        val mapping = mappings.save(mapping(id).copy(localFolderPath = root.toString()))
        val remote = mutableMapOf<String, List<DriveFileSummary>>()
        val calls = mutableListOf<String>()
        var catalogCalls = 0
        var available = GoogleDocumentType.entries.associateWith { listOf(it.officeMimeType, pdf, csv) }
        val engine = SyncEngine(id, mappings, state, { folderId ->
            calls += folderId
            remote.getValue(folderId)
        }, {
            catalogCalls++
            DriveExportCatalog(id, available.mapValues { (_, formats) -> formats.map(::DriveExportFormat) })
        })

        /** Configura os filhos imediatos da raiz antes da próxima rodada. */
        fun children(vararg items: DriveFileSummary) {
            remote[mapping.driveFolderId] = items.toList()
        }

        /** Simula uma transferência concluída pela futura fila com o relógio local independente do remoto. */
        fun confirm(file: DriveFileSummary, name: String = file.name, mime: String? = null): FileBinding {
            val local = write(root.resolve(name), now.plusSeconds(5))
            return FileBinding(file.id, Path.of(name), file.modifiedTime!!, local, mime).also { state.confirm(mapping, it) }
        }

        /** Compara somente o mapeamento padrão destes cenários, podendo trocar a seleção entre rodadas. */
        suspend fun plan(vararg choices: Pair<GoogleDocumentType, Set<String>>) =
            engine.compare(mapOf(*choices)).single().operations
    }

    /** Mantém o arquivo do banco fora da raiz varrida e encerra as corrotinas antes de fechá-lo. */
    private fun scenario(block: suspend Scenario.() -> Unit) = withDatabase { db ->
        runBlocking { Scenario(db).block() }
    }

    /** Usa caminho relativo mais nome, respeita pausas e separa criação de atualização por ID. */
    @Test
    fun comparesNestedFilesAndOnlyActiveMappingsOfThisAccount() = scenario {
        mappings.save(mapping.copy(id = null, driveFolderId = "pausa", enabled = false))
        val other = accounts.save(account("outra@example.invalid")).id!!
        mappings.save(mapping.copy(id = null, driveFolderId = "outra", accountId = other))
        children(folder("sub", "Pasta"), binary("igual"), binary("remoto"), binary("baixar"),
            binary("empate"), binary("sem-data").copy(modifiedTime = null),
            DriveFileSummary("link", "atalho", "application/vnd.google-apps.shortcut"))
        remote["sub"] = listOf(binary("igual", "outro-id"))
        write(root.resolve("igual"))
        write(root.resolve("baixar"), now.minusSeconds(1))
        write(root.resolve("Pasta/igual"), now.plusSeconds(1))
        write(root.resolve("Pasta/novo"))
        write(root.resolve("outra/nova"))
        write(root.resolve(".go-drive-sync-123.part"))
        write(root.resolve("empate"), text = "abcd")
        write(root.resolve("sem-data"))
        val ops = plan().associateBy { it.path.toString() }
        assertEquals(8, ops.size)
        assertEquals("igual", assertIs<UpToDate>(ops["igual"]).binding.driveFileId)
        assertNull(assertIs<Download>(ops["remoto"]).local)
        assertNotNull(assertIs<Download>(ops["baixar"]).local)
        assertEquals("outro-id", assertIs<Upload>(ops[Path.of("Pasta", "igual").toString()]).remote?.id)
        val create = assertIs<Upload>(ops[Path.of("Pasta", "novo").toString()])
        assertNull(create.remote)
        assertEquals("sub", create.parentFolderId)
        assertNull(assertIs<Upload>(ops[Path.of("outra", "nova").toString()]).parentFolderId)
        assertEquals(SyncConflict.SAME_TIME_DIFFERENT_SIZE, assertIs<Conflict>(ops["empate"]).reason)
        assertEquals(SyncConflict.INCOMPLETE_METADATA, assertIs<Conflict>(ops["sem-data"]).reason)
        assertEquals(listOf(mapping.driveFolderId, "sub"), calls)
        assertEquals(0, catalogCalls)
        assertTrue(state.bindings(mapping).isEmpty())
        assertFalse(Files.exists(root.resolve("remoto")))
    }

    /** Uma simples comparação não confirma downloads. Após reinício somente o ID confirmado pode ser removido. */
    @Test
    fun distinguishesFirstDownloadFromRenameAfterRestartAndHistoryCleanup() {
        val file = binary("A.pdf", "id-original")
        val root = temporaryFolder.newFolder().toPath()
        withDatabase { db -> runBlocking {
            val id = AccountRepository(db).save(account()).id!!
            val mappings = MappingRepository(db)
            val mapping = mappings.save(mapping(id).copy(localFolderPath = root.toString()))
            val state = SyncStateRepository(db)
            val engine = SyncEngine(id, mappings, state, { listOf(file) }, { error("Catálogo inesperado") })
            repeat(2) { assertIs<Download>(engine.compare().single().operations.single()) }
            write(root.resolve("A.pdf"))
            val ready = assertIs<UpToDate>(engine.compare().single().operations.single())
            state.confirm(mapping, ready.binding)
            val history = HistoryRepository(db)
            history.insert(entry(id, mapping.id))
            assertEquals(1, history.deleteOlderThan(date.plusYears(50)))
        } }
        Files.move(root.resolve("A.pdf"), root.resolve("B.pdf"))
        withDatabase { db -> runBlocking {
            val id = AccountRepository(db).findAll().single().id!!
            val mappings = MappingRepository(db)
            val state = SyncStateRepository(db)
            var items = listOf(file)
            val engine = SyncEngine(id, mappings, state, { items }, { error("Catálogo inesperado") })
            val plan = engine.compare().single()
            assertEquals(2, plan.operations.size)
            assertEquals(file.id, plan.operations.filterIsInstance<RemoveRemote>().single().previous.driveFileId)
            val upload = plan.operations.filterIsInstance<Upload>().single()
            assertEquals(Path.of("B.pdf"), upload.path)
            assertNull(upload.remote)
            assertEquals(plan.mapping.driveFolderId, upload.parentFolderId)
            items = listOf(file.copy(id = "homonimo"), file)
            val duplicates = engine.compare().single().operations
            assertEquals("homonimo", duplicates.filterIsInstance<Conflict>().single().remote?.id)
            assertEquals(file.id, duplicates.filterIsInstance<RemoveRemote>().single().previous.driveFileId)
            items = listOf(file.copy(id = "substituto"))
            assertTrue(engine.compare().single().operations.none { it is RemoveRemote })
            items = listOf(file.copy(modifiedTime = now.plusSeconds(2)))
            val conflict = engine.compare().single().operations.filterIsInstance<Conflict>().single()
            assertEquals(SyncConflict.BOTH_CHANGED, conflict.reason)
            items = listOf(file)
            mappings.update(plan.mapping.copy(syncDirection = SyncDirection.DOWNLOAD_ONLY))
            assertIs<Download>(engine.compare().single().operations.single())
        } }
    }

    /** As versões anteriores evitam transferências em ciclo e revelam mudança simultânea ou perda de acesso. */
    @Test
    fun comparesBothClocksAndSizeSinceLastConfirmation() = scenario {
        val file = binary("foto")
        val previous = confirm(file)
        children(file)
        assertEquals(previous, assertIs<UpToDate>(plan().single()).binding)
        children(file.copy(size = 8))
        assertIs<Download>(plan().single())
        write(root.resolve("foto"), previous.local.modifiedTime, "mudou")
        assertEquals(SyncConflict.BOTH_CHANGED, assertIs<Conflict>(plan().single()).reason)
        children(file)
        assertEquals(file, assertIs<Upload>(plan().single()).remote)
        children()
        assertEquals(SyncConflict.REMOTE_MISSING, assertIs<Conflict>(plan().single()).reason)
        mappings.update(mapping.copy(syncDirection = SyncDirection.DOWNLOAD_ONLY))
        children(file)
        assertTrue(plan().isEmpty())
    }

    /** Um erro em subpasta, cancelamento, ciclo ou nome inseguro jamais entrega parte da lista ao executor. */
    @Test
    fun rejectsIncompleteOrUnsafeTrees() = scenario {
        val file = binary("a")
        val previous = confirm(file)
        Files.delete(root.resolve("a"))
        children(file, folder("sub", "Pasta"))
        val failed = SyncEngine(id, mappings, state, {
            if (it == "sub") throw IOException("Leitura incompleta")
            remote.getValue(it)
        }, { error("Catálogo inesperado") })
        assertFailsWith<IOException> { failed.compare() }
        val cancelled = SyncEngine(id, mappings, state, { throw CancellationException() }, { error("Catálogo") })
        assertFailsWith<CancellationException> { cancelled.compare() }
        remote["sub"] = listOf(folder(mapping.driveFolderId, "ciclo"))
        assertFailsWith<IllegalStateException> { plan() }
        children(folder("1", "duplicada"), folder("2", "duplicada"))
        assertFailsWith<IllegalStateException> { plan() }
        for (name in listOf("..", "/fora", "a/b", "a\\b")) {
            children(binary(name))
            assertFailsWith<IllegalArgumentException> { plan() }
        }
        children(file)
        Files.delete(root)
        assertFailsWith<IOException> { plan() }
        assertEquals(listOf(previous), state.bindings(mapping))
    }

    /** Um link não pode importar conteúdo alheio nem servir como pasta de destino. */
    @Test
    fun refusesSymbolicLinks() = scenario {
        children()
        val outside = temporaryFolder.newFolder().toPath()
        Files.createSymbolicLink(root.resolve("atalho"), outside)
        assertFailsWith<IOException> { plan() }
        assertTrue(calls.isEmpty())
    }

    /** A escolha de cada MIME independe da versão do original e de haver uma saída Office ao lado. */
    @Test
    fun tracksEachOutputThroughSelectionRemovalAndRecreation() = scenario {
        val sheet = document("planilha", "Dados", SHEETS)
        val office = SHEETS.officeMimeType
        val choices = SHEETS to setOf(office, csv)
        children(sheet)
        val excel = confirm(sheet, "Dados.xlsx", office)
        val first = plan(choices)
        assertEquals(excel, first.filterIsInstance<UpToDate>().single().binding)
        val addition = first.filterIsInstance<Export>().single()
        assertEquals(csv, addition.mimeType)
        assertNull(addition.previous)
        assertEquals(Path.of("Dados.csv"), addition.path)
        val generated = confirm(sheet, "Dados.csv", csv)
        val before = catalogCalls
        assertEquals(2, plan(choices).filterIsInstance<UpToDate>().size)
        assertEquals(before, catalogCalls)
        children(sheet.copy(modifiedTime = now.plusSeconds(1)))
        assertEquals(setOf(excel, generated), plan(choices).filterIsInstance<Export>().map { it.previous }.toSet())
        assertEquals(before + 1, catalogCalls)
        children(sheet)
        Files.delete(root.resolve("Dados.xlsx"))
        assertEquals(excel, plan(choices).filterIsInstance<Export>().single().previous)
        confirm(sheet, "Dados.xlsx", office)
        val deselected = plan(SHEETS to setOf(office))
        assertEquals(generated, deselected.filterIsInstance<RemoveExport>().single().previous)
        assertEquals(excel, deselected.filterIsInstance<UpToDate>().single().binding)
        val none = plan(SHEETS to emptySet())
        assertEquals(2, none.size)
        assertEquals(setOf(excel, generated), none.filterIsInstance<RemoveExport>().map { it.previous }.toSet())
        assertTrue(Files.exists(root.resolve("Dados.csv")))
        // Só o executor elimina a cópia e confirma a remoção. Marcar de novo recria o CSV mesmo sem edição.
        Files.delete(root.resolve("Dados.csv"))
        assertTrue(state.forget(mapping, generated))
        assertEquals(csv, plan(choices).filterIsInstance<Export>().single().mimeType)
    }

    /** Recusar uma conversão preserva versões e bytes. A volta do formato sana inclusive a primeira tentativa. */
    @Test
    fun keepsUnavailableOutputsPendingWithoutDeletingOrAdvancingThem() = scenario {
        val old = document("doc", "Ata")
        val copy = confirm(old, "Ata.pdf", pdf)
        available = mapOf(DOCS to listOf(DOCS.officeMimeType))
        children(old)
        assertIs<UpToDate>(plan(DOCS to setOf(pdf)).single())
        val current = old.copy(modifiedTime = now.plusSeconds(10))
        val another = document("novo", "Notas")
        children(current, another)
        val selection = DOCS to setOf(pdf, DOCS.officeMimeType)
        val ops = plan(selection)
        assertEquals(4, ops.size)
        val failures = ops.filterIsInstance<Unavailable>()
        assertEquals(setOf(current, another), failures.map { it.remote }.toSet())
        assertTrue(failures.all { it.mimeType == pdf && it.reason == DriveExportFailure.EXPORT_FORMAT_UNSUPPORTED })
        assertEquals(2, ops.filterIsInstance<Export>().size)
        assertEquals(listOf(copy), state.bindings(mapping))
        assertEquals("abc", Files.readString(root.resolve("Ata.pdf")))
        assertFalse(Files.exists(root.resolve("Notas.pdf")))
        assertEquals(copy, assertIs<RemoveExport>(plan(DOCS to emptySet()).single()).previous)
        available = mapOf(DOCS to listOf(pdf, DOCS.officeMimeType))
        val retry = plan(selection).filterIsInstance<Export>()
        assertEquals(4, retry.size)
        assertEquals(current, retry.single { it.previous == copy }.remote)
    }

    /** Preserva nomes pessoais, binários e saídas de originais homônimos, inclusive em outra ordem de leitura. */
    @Test
    fun reservesDistinctNamesWithoutOverwritingPersonalOrBinaryFiles() = scenario {
        val first = document("a", "Resumo")
        val second = document("b", "Resumo")
        val binary = binary("Resumo (2).pdf")
        val linked = confirm(binary)
        write(root.resolve("Resumo.pdf"), text = "pessoal")
        Files.createDirectory(root.resolve("Resumo (3).pdf"))
        children(second, binary, first)
        val choices = DOCS to setOf(pdf)
        val ops = plan(choices)
        assertEquals(linked, ops.filterIsInstance<UpToDate>().single().binding)
        assertEquals(Path.of("Resumo.pdf"), ops.filterIsInstance<Upload>().single().path)
        val outputs = ops.filterIsInstance<Export>().associate { it.remote.id to it.path }
        assertEquals(mapOf("a" to Path.of("Resumo (4).pdf"), "b" to Path.of("Resumo (5).pdf")), outputs)
        children(first, binary, second)
        assertEquals(outputs, plan(choices).filterIsInstance<Export>().associate { it.remote.id to it.path })
        val owned = confirm(second, "Resumo (5).pdf", pdf)
        children(second, binary)
        val after = plan(choices)
        assertEquals(owned, after.filterIsInstance<UpToDate>().single { it.binding.exportMimeType == pdf }.binding)
        assertEquals(owned, plan(DOCS to emptySet()).filterIsInstance<RemoveExport>().single().previous)
        assertEquals("pessoal", Files.readString(root.resolve("Resumo.pdf")))
    }

    /** Uma cópia editada, desmarcada ou sem o original visível não pode virar upload independente. */
    @Test
    fun neverUploadsManagedCopiesEvenWhenEditedOrShadowedByBinary() = scenario {
        val sheet = document("planilha", "Dados", SHEETS)
        val copy = confirm(sheet, "Dados.csv", csv)
        write(root.resolve("Dados.csv"), text = "alterado")
        write(root.resolve("pessoal.csv"))
        children(sheet)
        val selected = SHEETS to setOf(csv)
        val ops = plan(selected)
        val restore = ops.filterIsInstance<Export>().single()
        assertEquals(copy, restore.previous)
        assertTrue(restore.preserveLocal)
        assertEquals(Path.of("pessoal.csv"), ops.filterIsInstance<Upload>().single().path)
        children()
        assertEquals(Path.of("pessoal.csv"), assertIs<Upload>(plan(selected).single()).path)
        children(sheet, binary("Dados.csv", "outro"))
        val conflict = plan(selected)
        assertEquals("outro", conflict.filterIsInstance<Conflict>().single().remote?.id)
        assertTrue(conflict.none { it is Download || it is RemoveRemote })
        mappings.update(mapping.copy(syncDirection = SyncDirection.DOWNLOAD_ONLY))
        children(sheet)
        val removal = assertIs<RemoveExport>(plan(SHEETS to emptySet()).single())
        assertEquals(copy, removal.previous)
        assertTrue(removal.preserveLocal)
    }

    /** Uma raiz compartilhada não torna pública a saída gerenciada por outro vínculo, mesmo pausado. */
    @Test
    fun protectsExportsInOverlappingRootsAndReservesPlannedDestinations() = scenario {
        val sub = Files.createDirectory(root.resolve("sub"))
        val other = accounts.save(account("outra@example.invalid")).id!!
        val paused = mappings.save(mapping(other).copy(localFolderPath = sub.toString(), enabled = false))
        val version = write(sub.resolve("Ata.pdf"))
        state.confirm(paused, FileBinding("privado", Path.of("Ata.pdf"), now, version, pdf))
        write(sub.resolve("pessoal.pdf"))
        val nested = mappings.save(mapping.copy(id = null, localFolderPath = sub.toString(), driveFolderId = "outra"))
        children(folder("sub", "sub"))
        remote["sub"] = listOf(document("doc1", "Ata"))
        remote[nested.driveFolderId] = listOf(document("doc2", "Ata"))
        val plans = engine.compare(mapOf(DOCS to setOf(pdf)))
        val exports = plans.map { plan ->
            val upload = plan.operations.filterIsInstance<Upload>().single()
            assertEquals("pessoal.pdf", upload.path.fileName.toString())
            plan.operations.filterIsInstance<Export>().single().path.fileName.toString()
        }
        assertEquals(listOf("Ata (2).pdf", "Ata (3).pdf"), exports)
        assertTrue(plans.flatMap { it.operations }.none { it is RemoveExport })
    }

    /** A preferência ausente usa Office, sem duplicar extensão. A conta compartilha um catálogo por rodada. */
    @Test
    fun reusesAccountCatalogAcrossMappingsAndChecksOwnership() = scenario {
        val other = mappings.save(mapping.copy(id = null, driveFolderId = "segundo",
            localFolderPath = temporaryFolder.newFolder().absolutePath, syncDirection = SyncDirection.DOWNLOAD_ONLY))
        children(document("d", "Ata.DOCX"), document("s", "Slides", SLIDES))
        remote[other.driveFolderId] = listOf(document("p", "Dados", SHEETS))
        val plans = engine.compare()
        assertEquals(listOf(mapping, other), plans.map { it.mapping })
        assertEquals(setOf("Ata.DOCX", "Slides.pptx", "Dados.xlsx"),
            plans.flatMap { it.operations }.map { assertIs<Export>(it).path.toString() }.toSet())
        assertEquals(1, catalogCalls)
        val wrong = SyncEngine(id, mappings, state, { remote.getValue(it) }, { DriveExportCatalog(id + 1, emptyMap()) })
        assertFailsWith<IllegalArgumentException> { wrong.compare() }
    }
}
