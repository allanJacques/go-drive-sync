package com.godrivesync.drive.sync

import com.google.api.client.http.HttpTransport
import com.google.api.client.http.LowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpRequest
import com.google.api.client.testing.http.MockLowLevelHttpResponse
import com.godrivesync.data.db.repositories.*
import com.godrivesync.data.models.*
import com.godrivesync.data.security.LocalTokenKeyStore
import com.godrivesync.drive.api.*
import com.godrivesync.drive.auth.*
import com.godrivesync.ui.screens.sync.ManualSync
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.Test
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Exercita o SDK real com transporte simulado, H2 em disco e arquivos exclusivos de cada teste. */
class SyncExecutionTest : RepositoryTestSupport() {
    /** Mantém o relógio independente dos tempos locais produzidos pelo sistema de arquivos. */
    private val now = Instant.parse("2027-01-01T10:00:00Z")
    private val pdf = "application/pdf"
    private val docs = GoogleDocumentType.DOCS
    private val text = "text/plain"

    /** Transporte que verifica a autenticação e permite escolher respostas por método, URI e corpo. */
    private class Server : HttpTransport() {
        val origin = URI("https://drive.example.invalid")
        lateinit var respond: MockLowLevelHttpRequest.(String, URI) -> MockLowLevelHttpResponse

        /** Simula também o transporte padrão do JDK, que precisa de override para PATCH. */
        override fun supportsMethod(method: String): Boolean = method != "PATCH"

        /** Cada requisição tem seu próprio objeto mesmo no teste com três transferências simultâneas. */
        override fun buildRequest(method: String, url: String): LowLevelHttpRequest =
            object : MockLowLevelHttpRequest(url) {
                /** O endereço de teste nunca sai deste processo. */
                override fun execute(): MockLowLevelHttpResponse {
                    assertEquals("Bearer acesso", getFirstHeaderValue("Authorization"))
                    val actual = getFirstHeaderValue("X-HTTP-Method-Override") ?: method
                    return respond(actual, URI(url))
                }
            }
    }

    /** Resposta JSON do SDK. A mesma função simula recusas de catálogo e do endpoint de mídia. */
    private fun json(body: String, status: Int = 200) = MockLowLevelHttpResponse()
        .setStatusCode(status).setContentType("application/json").setContent(body)

    /** Metadados mínimos de um arquivo conhecido pelo servidor de teste. */
    private fun file(id: String, name: String, mime: String = pdf, parent: String = "pasta-remota",
        time: Instant = now, sha: String? = null, trash: Boolean = false): String =
        """{"id":"$id","name":"$name","mimeType":"$mime","parents":["$parent"],"size":"3","trashed":$trash,
            "modifiedTime":"$time"${if (sha == null) "" else ""","sha256Checksum":"$sha""""}}"""

    /** Instala ou reabre a mesma conta e mapeamento. O token e a chave são descartáveis. */
    private inner class Session(db: Database, server: Server, val root: Path) {
        val state = SyncStateRepository(db)
        val mappings = MappingRepository(db)
        val accounts = AccountAuthorizationService(AccountRepository(db),
            LocalTokenKeyStore(temporaryFolder.root.toPath().resolve("chave/key")),
            { OAuthCredentials("acesso", "refresh", now.plusSeconds(3600)) }, { "conta@example.invalid" })
        val manager = AccountCredentialManager(accounts, { OAuthConfiguration("cliente", "segredo") },
            server, "${server.origin}/token", server.origin, Clock.fixed(now, ZoneOffset.UTC))
        lateinit var mapping: FolderMapping
        lateinit var client: DriveApiClient
        lateinit var engine: SyncEngine

        /** Instancia um motor novo para testar inclusive o reinício com o banco reaberto. */
        suspend fun open(server: Server, limit: Int) {
            val id = accounts.listAccounts().singleOrNull()?.id ?: accounts.authorizeAndSave().id
            mapping = mappings.findByAccountId(id).firstOrNull() ?: mappings.save(
                mapping(id).copy(localFolderPath = root.toString()))
            client = DriveApiClient(id, manager, server, "${server.origin}/")
            engine = SyncEngine(client, mappings, state, SyncConcurrency(limit))
        }

        /** Coleta antes da rodada, inclusive quando ela termina quase instantaneamente. */
        suspend fun execute(formats: Set<String> = emptySet()): List<SyncEvent> = coroutineScope {
            val events = mutableListOf<SyncEvent>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { engine.events.toList(events) }
            val progress = engine.synchronize(mapping.id) { mapOf(docs to formats) }
            collector.cancelAndJoin()
            assertEquals(SyncPhase.COMPLETED, progress.phase)
            assertEquals(1f, progress.fraction)
            assertEquals(progress.total, progress.completed)
            assertEquals(progress.completed, events.size)
            assertEquals(progress.failed, events.count { it.outcome == SyncOutcome.FAILED })
            events
        }
    }

    /** Cada chamada fecha o H2, permitindo conferir a recuperação sem manter a sessão anterior viva. */
    private fun session(server: Server, root: Path = temporaryFolder.newFolder().toPath(), limit: Int = 3,
        block: suspend Session.() -> Unit) = withDatabase { db ->
        runBlocking {
            val session = Session(db, server, root)
            session.open(server, limit)
            session.block()
            Files.walk(root).use { paths -> assertFalse(paths.anyMatch { it.toString().endsWith(".part") }) }
        }
    }

    /** A barreira só abre com três mídias em paralelo na mesma conta. O quarto pedido deve esperar. */
    @Test
    fun boundedParallelDownloadsAndProgress() {
        val server = Server()
        val started = CountDownLatch(3)
        val busy = AtomicInteger()
        val peak = AtomicInteger()
        val items = (1..8).associate { "id$it" to file("id$it", "arquivo$it") }
        server.respond = { method, uri ->
            assertEquals("GET", method)
            val id = uri.path.substringAfterLast('/')
            when {
                id == "files" -> json("""{"files":[${items.values.joinToString()}]}""")
                uri.path.startsWith("/download/") -> {
                    peak.accumulateAndGet(busy.incrementAndGet(), ::maxOf)
                    started.countDown()
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    busy.decrementAndGet()
                    MockLowLevelHttpResponse().setContent("abc")
                }
                uri.query.contains("canDownload") ->
                    json("""{"mimeType":"$pdf","size":"3","capabilities":{"canDownload":true}}""")
                else -> json(items.getValue(id))
            }
        }
        session(server) {
            val events = execute()
            assertEquals(3, peak.get())
            assertEquals(items.keys, events.map { it.driveFileId }.toSet())
            assertTrue(events.all { it.outcome == SyncOutcome.SUCCESS && it.bytes == 3L })
            assertEquals(8, state.bindings(mapping).size)
            assertTrue(execute().all { it.operation is SyncOperation.UpToDate })
            val paused = mappings.save(mapping.copy(id = null, enabled = false))
            assertFailsWith<IllegalStateException> { engine.synchronize(paused.id) }
            assertEquals(SyncPhase.FAILED, engine.progress.value.phase)
        }
    }

    /** Simula uma recusa após a consulta e outra já no catálogo, sem prejudicar o formato aceito. */
    @Test
    fun independentFormatsAndSelection() {
        val server = Server()
        var version = now
        var acceptPdf = true
        val exports = AtomicInteger()
        val catalog = AtomicInteger()
        val document = { file("doc", "Ata", docs.mimeType, time = version) }
        server.respond = { _, uri ->
            when (uri.path.substringAfterLast('/')) {
                "files" -> json("""{"files":[${document()}]}""")
                "doc" -> json(document())
                "about" -> {
                    catalog.incrementAndGet()
                    json("""{"exportFormats":{"${docs.mimeType}":["$pdf","$text"]}}""")
                }
                "export" -> {
                    exports.incrementAndGet()
                    if (uri.query.contains(pdf) && !acceptPdf) {
                        json("""{"error":{"code":400,"errors":[{"reason":"conversionNotSupported"}]}}""", 400)
                    } else MockLowLevelHttpResponse().setContent("versão $version")
                }
                else -> fail(uri.toString())
            }
        }
        session(server) {
            val original = root.resolve("Ata.pdf")
            assertEquals(SyncOutcome.SUCCESS, execute(setOf(pdf)).single().outcome)
            val previous = Files.readString(original)
            version = now.plusSeconds(5)
            acceptPdf = false
            val events = execute(setOf(pdf, text, "application/zip")).associateBy { it.exportMimeType }
            assertEquals(3, events.size)
            assertEquals(DriveExportStage.CATALOG, events.getValue("application/zip").stage)
            assertEquals(DriveExportStage.EXPORT, events.getValue(pdf).stage)
            assertEquals(400, events.getValue(pdf).statusCode)
            assertEquals(2, events.values.count { it.reason == DriveExportFailure.EXPORT_FORMAT_UNSUPPORTED })
            assertTrue(events.values.all { it.driveFileId == "doc" && it.sourceMimeType == docs.mimeType })
            assertEquals(3, exports.get())
            assertEquals(3, catalog.get())
            assertEquals(previous, Files.readString(original))
            assertEquals("versão $version", Files.readString(root.resolve("Ata.txt")))
            assertEquals(2, state.bindings(mapping).size)
            acceptPdf = true
            assertTrue(execute(setOf(text, pdf)).all { it.outcome == SyncOutcome.SUCCESS })
            assertEquals("versão $version", Files.readString(original))

            // Um plano de limpeza antigo não prevalece quando a seleção é atualizada.
            var reads = 0
            val changed = engine.synchronize { mapOf(docs to if (++reads == 1) setOf(text) else setOf(pdf, text)) }
            assertEquals(1, changed.skipped)
            assertTrue(Files.exists(original))
            assertTrue(execute(setOf(text)).any { it.operation is SyncOperation.RemoveExport })
            assertFalse(Files.exists(original))
            assertEquals(text, state.bindings(mapping).single().exportMimeType)
            Files.writeString(root.resolve("Ata.txt"), "edição pessoal")
            assertEquals(SyncOutcome.SUCCESS, execute().single().outcome)
            assertTrue(state.bindings(mapping).isEmpty())
            val backup = Files.list(root).use { it.toList().single() }
            assertEquals("edição pessoal", Files.readString(backup))
            assertTrue(execute().isEmpty())
        }
    }

    /** A e o homônimo têm IDs diferentes. A criação de B chega ao servidor, mas sua resposta se perde. */
    @Test
    fun lostUploadResponseAfterRenameAndRestart() {
        val root = temporaryFolder.newFolder().toPath()
        val server = Server()
        val original = root.resolve("A.pdf")
        Files.writeString(original, "abc")
        val sha = runBlocking { original.checksum() }
        val remote = ConcurrentHashMap<String, String>()
        remote["antigo"] = file("antigo", "A.pdf")
        remote["outro"] = file("outro", "A.pdf")
        val creations = AtomicInteger()
        server.respond = { method, uri ->
            val id = uri.path.substringAfterLast('/')
            when {
                method == "GET" && id == "files" -> json("""{"files":[${remote.values.joinToString()}]}""")
                id == "generateIds" -> json("""{"ids":["novo"]}""")
                // Após remover o ID antigo, o homônimo restante pode voltar ao computador.
                id == "outro" && uri.query.contains("canDownload") ->
                    json("""{"mimeType":"$pdf","size":"3","capabilities":{"canDownload":true}}""")
                id == "outro" && uri.path.startsWith("/download/") -> MockLowLevelHttpResponse().setContent("xyz")
                method == "GET" -> json(remote.getValue(id))
                method == "PATCH" && id == "antigo" -> {
                    assertTrue(contentAsString.contains("trashed"))
                    remote.remove(id)
                    json("""{"id":"antigo","trashed":true}""")
                }
                method == "POST" && uri.path == "/upload/drive/v3/files" -> {
                    assertTrue(contentAsString.contains(""""id":"novo""""))
                    creations.incrementAndGet()
                    remote["novo"] = file("novo", "B.pdf", sha = sha)
                    throw IOException("Resposta perdida")
                }
                else -> fail("$method $uri")
            }
        }
        session(server, root, 1) {
            state.confirm(mapping, FileBinding("antigo", Path.of("A.pdf"), now, original.version()!!))
            Files.move(original, root.resolve("B.pdf"))
            val events = execute()
            assertEquals(1, events.count { it.outcome == SyncOutcome.FAILED })
            assertEquals("novo", state.pending(mapping).single().id)
        }
        session(server, root) {
            repeat(2) { assertTrue(execute().none { it.outcome == SyncOutcome.FAILED }) }
            assertTrue(state.pending(mapping).isEmpty())
            assertEquals("xyz", Files.readString(original))
            assertEquals(1, creations.get())
            assertEquals(setOf("novo", "outro"), remote.keys)
            assertEquals("novo", state.bindings(mapping).single { it.relativePath == Path.of("B.pdf") }.driveFileId)
        }
    }

    /** Dois envios de uma subpasta nova compartilham o pai. A edição seguinte mantém o ID do binário. */
    @Test
    fun nestedCreatesAndUpdateById() {
        val server = Server()
        val sequence = AtomicInteger()
        val remote = ConcurrentHashMap<String, String>()
        val updates = AtomicInteger()
        server.respond = { method, uri ->
            val id = uri.path.substringAfterLast('/')
            when {
                method == "GET" && id == "files" -> {
                    val list = remote.filter { (key, _) -> (key == "id1") == uri.query.contains("pasta-remota") }
                    json("""{"files":[${list.values.joinToString()}]}""")
                }
                id == "generateIds" -> json("""{"ids":["id${sequence.incrementAndGet()}"]}""")
                method == "GET" -> json(remote.getValue(id))
                method == "POST" && uri.path == "/drive/v3/files" -> {
                    remote["id1"] = file("id1", "sub", "application/vnd.google-apps.folder")
                    json("""{"id":"id1"}""")
                }
                method == "POST" -> {
                    val body = contentAsString
                    assertTrue(body.contains(""""parents":["id1"]"""))
                    val reserved = Regex(""""id":"(id[23])"""").find(body)!!.groupValues[1]
                    val name = if (body.contains("a.txt")) "a.txt" else "b.txt"
                    remote[reserved] = file(reserved, name, parent = "id1")
                    json("""{"id":"$reserved"}""")
                }
                method == "PATCH" -> {
                    assertTrue(contentAsString.contains("xyz"))
                    updates.incrementAndGet()
                    remote[id] = file(id, "a.txt", parent = "id1", time = now.plusSeconds(3))
                    json("""{"id":"$id"}""")
                }
                else -> fail("$method $uri")
            }
        }
        session(server) {
            val sub = Files.createDirectory(root.resolve("sub"))
            for (name in listOf("a.txt", "b.txt")) Files.writeString(sub.resolve(name), "abc")
            assertTrue(execute().all { it.outcome == SyncOutcome.SUCCESS })
            assertEquals(3, sequence.get())
            val target = sub.resolve("a.txt")
            Files.writeString(target, "xyz")
            Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.from(now.plusSeconds(10)))
            assertTrue(execute().all { it.outcome == SyncOutcome.SUCCESS })
            assertEquals(1, updates.get())
            assertTrue(execute().all { it.operation is SyncOperation.UpToDate })
            assertEquals(3, sequence.get())
            assertTrue(state.pending(mapping).isEmpty())
        }
    }

    /** O servidor aceita a lixeira antes de cancelar. A próxima execução cria B uma só vez. */
    @Test
    fun cancellationBetweenTrashAndCreation() {
        val server = Server()
        val root = temporaryFolder.newFolder().toPath()
        val target = Files.writeString(root.resolve("B.pdf"), "abc")
        val before = file("anterior", "A.pdf")
        var trashed = false
        var created = false
        lateinit var job: Job
        server.respond = { method, uri ->
            val id = uri.path.substringAfterLast('/')
            when {
                method == "GET" && id == "files" -> {
                    val list = listOfNotNull(before.takeUnless { trashed }, file("novo", "B.pdf").takeIf { created })
                    json("""{"files":[${list.joinToString()}]}""")
                }
                method == "PATCH" -> {
                    assertEquals("anterior", id)
                    trashed = true
                    job.cancel()
                    json("""{"id":"anterior","trashed":true}""")
                }
                id == "anterior" -> json(file(id, "A.pdf", trash = trashed))
                id == "generateIds" -> json("""{"ids":["novo"]}""")
                method == "POST" -> {
                    assertFalse(created)
                    created = true
                    json("""{"id":"novo"}""")
                }
                id == "novo" -> json(file(id, "B.pdf"))
                else -> fail("$method $uri")
            }
        }
        session(server, root, 1) {
            state.confirm(mapping, FileBinding("anterior", Path.of("A.pdf"), now, target.version()!!))
            coroutineScope {
                job = launch(start = CoroutineStart.LAZY) { engine.synchronize() }
                job.start()
                job.join()
            }
            assertTrue(trashed && !created)
            assertEquals(SyncPhase.CANCELLED, engine.progress.value.phase)
            assertEquals(PendingAction.TRASH, state.pending(mapping).single().action)
        }
        session(server, root) {
            assertEquals(SyncOutcome.SUCCESS, execute().single().outcome)
            assertTrue(created)
            assertTrue(state.pending(mapping).isEmpty())
            assertEquals("novo", state.bindings(mapping).single().driveFileId)
            assertIs<SyncOperation.UpToDate>(execute().single().operation)
        }
    }

    /** O arquivo já foi publicado antes da queda. A recuperação não cria outra saída nem envia a cópia. */
    @Test
    fun recoveredExportDoesNotBecomeUpload() {
        val server = Server()
        val root = temporaryFolder.newFolder().toPath()
        val target = Files.writeString(root.resolve("Ata.pdf"), "cópia completa")
        server.respond = { method, uri ->
            assertEquals("GET", method)
            assertEquals("/drive/v3/files", uri.path)
            json("""{"files":[${file("doc", "Ata", docs.mimeType)}]}""")
        }
        session(server, root) {
            state.begin(mapping, PendingSync(target.fileName, PendingAction.PUBLISH, "doc", exportMime = pdf,
                remoteTime = now, local = target.version(), sha256 = target.checksum()))
        }
        session(server, root) {
            assertIs<SyncOperation.UpToDate>(execute(setOf(pdf)).single().operation)
            assertTrue(state.pending(mapping).isEmpty())
            assertEquals(pdf, state.bindings(mapping).single().exportMimeType)
            assertFalse(Files.exists(root.resolve("Ata (2).pdf")))
        }
    }

    /** Em somente download a renomeação mantém B local e restaura A. Nenhum verbo altera o Drive. */
    @Test
    fun renameInDownloadOnly() {
        val server = Server()
        val original = file("original", "A.pdf")
        server.respond = { method, uri ->
            assertEquals("GET", method)
            when {
                uri.path.endsWith("/files") -> json("""{"files":[$original]}""")
                uri.path.startsWith("/download/") -> MockLowLevelHttpResponse().setContent("abc")
                uri.query.contains("canDownload") ->
                    json("""{"mimeType":"$pdf","size":"3","capabilities":{"canDownload":true}}""")
                else -> json(original)
            }
        }
        session(server) {
            mapping = mapping.copy(syncDirection = SyncDirection.DOWNLOAD_ONLY)
            mappings.update(mapping)
            val target = Files.writeString(root.resolve("B.pdf"), "xyz")
            state.confirm(mapping, FileBinding("original", Path.of("A.pdf"), now, target.version()!!))
            assertEquals(SyncOutcome.SUCCESS, execute().single().outcome)
            assertEquals("xyz", Files.readString(target))
            assertEquals("abc", Files.readString(root.resolve("A.pdf")))
        }
    }

    /** Uma queda antes do POST conserva a reserva. Uma resposta incerta sem checksum usa a mídia do ID. */
    @Test
    fun retryReservedCreationAndRecoverMissingDigest() {
        val server = Server()
        val root = temporaryFolder.newFolder().toPath()
        val target = Files.writeString(root.resolve("arquivo.txt"), "abc")
        var accepted = false
        val remote = file("reservado", "arquivo.txt")
        server.respond = { method, uri ->
            val id = uri.path.substringAfterLast('/')
            when {
                id == "files" && method == "GET" -> json(if (accepted) """{"files":[$remote]}""" else """{"files":[]}""")
                id == "reservado" && !accepted -> json("""{"error":{"code":404}}""", 404)
                method == "POST" -> {
                    assertFalse(accepted)
                    assertTrue(contentAsString.contains(""""id":"reservado""""))
                    accepted = true
                    throw IOException("Resposta perdida")
                }
                id == "reservado" && uri.query.contains("canDownload") ->
                    json("""{"mimeType":"text/plain","size":"3","capabilities":{"canDownload":true}}""")
                id == "reservado" && uri.path.startsWith("/download/") -> MockLowLevelHttpResponse().setContent("xyz")
                id == "reservado" -> json(remote)
                else -> fail("$method $uri")
            }
        }
        session(server, root) {
            state.begin(mapping, PendingSync(target.fileName, PendingAction.CREATE, "reservado", mapping.driveFolderId,
                local = target.version(), sha256 = target.checksum()))
            Files.writeString(target, "xyz")
        }
        session(server, root) {
            assertEquals(SyncOutcome.FAILED, execute().single().outcome)
            assertTrue(accepted)
        }
        session(server, root) {
            assertIs<SyncOperation.UpToDate>(execute().single().operation)
            assertTrue(state.pending(mapping).isEmpty())
            assertEquals("reservado", state.bindings(mapping).single().driveFileId)
        }
    }

    /** Catálogo indisponível mantém cada saída pendente e não impede um download binário independente. */
    @Test
    fun temporaryCatalogFailureIsNotAnUnsupportedConversion() {
        val server = Server()
        val binary = file("bin", "B.pdf")
        val count = AtomicInteger()
        server.respond = { _, uri ->
            when {
                uri.path.endsWith("/files") -> json("""{"files":[$binary,${file("doc", "Ata", docs.mimeType)}]}""")
                uri.path.endsWith("/about") -> {
                    count.incrementAndGet()
                    json("""{"error":{"code":503}}""", 503)
                }
                uri.path.startsWith("/download/") -> MockLowLevelHttpResponse().setContent("abc")
                uri.query.contains("canDownload") ->
                    json("""{"mimeType":"$pdf","size":"3","capabilities":{"canDownload":true}}""")
                else -> json(binary)
            }
        }
        session(server) {
            val failed = execute(setOf(pdf, text)).filter { it.outcome == SyncOutcome.FAILED }
            assertEquals(1, count.get())
            assertEquals(setOf(text, pdf), failed.map { it.exportMimeType }.toSet())
            assertTrue(failed.all { it.reason == null && it.statusCode == 503 && it.stage == DriveExportStage.CATALOG })
            assertEquals("bin", state.bindings(mapping).single().driveFileId)
            assertEquals("abc", Files.readString(root.resolve("B.pdf")))
        }
    }

    /** Uma edição entre publicação e retomada não pode ser enviada ao Drive como arquivo independente. */
    @Test
    fun uncertainExportKeepsItsPathWithoutBlockingAnotherFormat() {
        val server = Server()
        val root = temporaryFolder.newFolder().toPath()
        val target = Files.writeString(root.resolve("Ata.pdf"), "cópia")
        val original = file("doc", "Ata", docs.mimeType)
        server.respond = { method, uri ->
            assertEquals("GET", method)
            when (uri.path.substringAfterLast('/')) {
                "files" -> json("""{"files":[$original]}""")
                "about" -> json("""{"exportFormats":{"${docs.mimeType}":["$pdf","$text"]}}""")
                "doc" -> json(original)
                "export" -> {
                    assertTrue(uri.query.contains(text))
                    MockLowLevelHttpResponse().setContent("texto")
                }
                else -> fail(uri.toString())
            }
        }
        session(server, root) {
            state.begin(mapping, PendingSync(target.fileName, PendingAction.PUBLISH, "doc", exportMime = pdf,
                remoteTime = now, local = target.version(), sha256 = target.checksum()))
            Files.writeString(target, "edição de outra pessoa")
        }
        session(server, root) {
            val events = execute(setOf(pdf, text))
            assertEquals(2, events.size)
            assertIs<SyncOperation.RecoveryFailure>(events.single { it.outcome == SyncOutcome.FAILED }.operation)
            assertEquals("edição de outra pessoa", Files.readString(target))
            assertEquals("texto", Files.readString(root.resolve("Ata.txt")))
            assertEquals(pdf, state.pending(mapping).single().exportMime)
            assertEquals(text, state.bindings(mapping).single().exportMimeType)
        }
    }

    /** O comando da janela respeita o cartão escolhido, ignora clique repetido e apresenta o fim da rodada. */
    @Test
    fun manualActionRunsOnlyTheSelectedMapping() {
        val server = Server()
        val calls = AtomicInteger()
        server.respond = { method, uri ->
            assertEquals("GET", method)
            assertTrue(uri.query.contains("pasta-remota"))
            calls.incrementAndGet()
            json("""{"files":[]}""")
        }
        session(server) {
            mappings.save(mapping.copy(id = null, driveFolderId = "outra",
                localFolderPath = temporaryFolder.newFolder().absolutePath))
            val owner = accounts.listAccounts().single()
            coroutineScope {
                val manual = ManualSync(this) { engine }
                manual.start(owner, mapping.id!!)
                manual.start(owner, mapping.id!!)
                withTimeout(5000) { while (manual.busy) yield() }
                assertEquals(SyncPhase.COMPLETED, manual.progress.phase)
                assertEquals(1, calls.get())
                manual.retainAccounts(emptySet())
                assertEquals(SyncPhase.IDLE, manual.progress.phase)
            }
        }
    }
}
