package com.godrivesync.ui.components.drive

import com.godrivesync.data.models.SavedAccount
import com.godrivesync.drive.api.DriveFileSummary
import com.godrivesync.drive.auth.CredentialException
import com.godrivesync.drive.auth.CredentialFailure
import kotlinx.coroutines.*
import org.junit.Test
import java.time.Instant
import kotlin.test.*

/** Controla o momento de cada resposta sem chamar o Google nem depender da velocidade da rede. */
class DriveFolderPickerViewModelTest {
    /** Monta metadados fictícios com o ID real do pai, como nas respostas da API. */
    private fun folder(id: String, parent: String, name: String = id) =
        DriveFileSummary(id, name, "application/vnd.google-apps.folder", parents = listOf(parent))

    /** A antecipação busca apenas o ramo aberto. O catálogo posterior descarta itens fora da raiz. */
    @Test
    fun `navega antes do catalogo e conserva expansoes por id`() {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val roots = listOf(folder("b", "real", "Fotos"), folder("a", "real", "Arquivos"))
        val children = listOf(folder("d", "a", "Dados"), folder("c", "a", "Dados"))
        val deep = folder("e", "c")
        val calls = mutableListOf<List<String>?>()
        val catalog = CompletableDeferred<List<DriveFileSummary>>()
        val model = DriveFolderPickerViewModel(scope, Dispatchers.Unconfined) { parents ->
            calls.add(parents)
            when (parents) {
                listOf("root") -> roots
                listOf("a", "b") -> children
                listOf("c", "d") -> listOf(deep)
                listOf("e") -> emptyList()
                null -> catalog.await()
                else -> error("Consulta inesperada")
            }
        }
        try {
            assertTrue(calls.isEmpty())
            model.open(null)
            assertEquals(listOf(listOf("root"), listOf("a", "b"), null), calls)
            assertTrue(model.index.children.getValue("b").isEmpty())
            assertNull(model.index.children["c"])
            model.toggle("b")
            assertFalse("b" in model.expanded)
            assertNull(model.selectedId)
            model.toggle("a")
            assertEquals("a", model.selectedId)
            assertEquals(listOf("c", "d"), calls.last())
            model.toggle("c")
            assertEquals("c", model.selectedId)
            model.select("e")
            model.toggle("a")
            assertEquals(setOf("root", "c"), model.expanded)
            assertEquals("e", model.selectedId)
            model.toggle("a")
            assertEquals("a", model.selectedId)
            assertEquals(listOf("root", "a", "c", "e"), model.index.path("e").map { it.id })
            catalog.complete(roots + children + deep + folder("externa", "outraRaiz") + folder("solta", "externa"))
            assertTrue(model.index.complete)
            assertEquals(setOf("root", "a", "b", "c", "d", "e"), model.index.nodes.keys)
            model.close()
            model.open("d")
            assertEquals("d", model.selectedId)
            assertEquals(5, calls.size)
        } finally {
            scope.cancel()
        }
    }

    /** Mesmo uma resposta que ignora cancelamento não substitui os dados de uma atualização mais nova. */
    @Test
    fun `descarta resultado antigo e oferece nova tentativa apos falha`() {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val delayed = CompletableDeferred<List<DriveFileSummary>>()
        var calls = 0
        val model = DriveFolderPickerViewModel(scope, Dispatchers.Unconfined) {
            when (++calls) {
                1 -> withContext(NonCancellable) { delayed.await() }
                2 -> throw CredentialException(CredentialFailure.REAUTHORIZATION_REQUIRED, "resposta confidencial")
                else -> emptyList()
            }
        }
        try {
            model.open(null)
            model.refresh()
            assertEquals("Reconecte esta conta na tela Contas.", model.error)
            model.refresh()
            delayed.complete(listOf(folder("antiga", "real")))
            assertNull(model.error)
            assertTrue(model.index.complete)
            assertTrue(model.index.children.getValue("root").isEmpty())
            model.select("root")
            model.close()
            assertNull(model.selectedId)
        } finally {
            scope.cancel()
        }
    }

    /** Um lote atrasado não pode reintroduzir uma pasta removida do catálogo durante a consulta. */
    @Test
    fun `catalogo completo prevalece sobre a antecipacao e abre caminho da edicao`() {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val root = folder("a", "real")
        val child = folder("b", "a")
        val catalog = CompletableDeferred<List<DriveFileSummary>>()
        val batch = CompletableDeferred<List<DriveFileSummary>>()
        val model = DriveFolderPickerViewModel(scope, Dispatchers.Unconfined) {
            when (it) {
                listOf("root") -> listOf(root)
                listOf("a") -> listOf(child)
                null -> catalog.await()
                else -> batch.await()
            }
        }
        try {
            model.open("c")
            model.toggle("a")
            catalog.complete(listOf(root, child, folder("c", "b")))
            batch.complete(listOf(folder("antiga", "b")))
            // A abertura explícita de "a" substitui o valor em edição mesmo se "c" chegar depois.
            assertEquals("a", model.selectedId)
            assertEquals(setOf("root", "a"), model.expanded)
            assertEquals("c", model.index.children.getValue("b").single().id)
            model.close()
            model.open("c")
            assertEquals(setOf("root", "a", "b"), model.expanded)
            assertEquals("c", model.selectedId)
        } finally {
            scope.cancel()
        }
    }

    /** A troca de conta conserva o cache individual. A saída remove a entrada e cancela a leitura. */
    @Test
    fun `cache isola contas e cancela consulta da conta removida`() {
        val scope = CoroutineScope(Dispatchers.Unconfined + Job())
        val first = SavedAccount(1, "um@example.invalid", Instant.EPOCH, false)
        val second = first.copy(id = 2, email = "dois@example.invalid")
        var cancelled = false
        val cache = DriveFolderTreeCache { account ->
            DriveFolderPickerViewModel(scope, Dispatchers.Unconfined) {
                if (account.id == 1) try { awaitCancellation() } finally { cancelled = true }
                emptyList()
            }
        }
        try {
            val a = cache.forAccount(first)
            val b = cache.forAccount(second)
            a.open(null)
            b.open(null)
            assertFalse(a.index.complete)
            assertTrue(b.index.complete)
            assertSame(a, cache.forAccount(first.copy(isDefault = true)))
            cache.retainAccounts(setOf(2))
            assertTrue(cancelled)
            assertNotSame(a, cache.forAccount(first))
            assertSame(b, cache.forAccount(second))
        } finally {
            scope.cancel()
        }
    }
}
