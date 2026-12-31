package com.godrivesync.ui.components.drive

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.godrivesync.drive.api.DriveFileSummary
import com.godrivesync.ui.theme.AppStyle
import com.godrivesync.ui.theme.GoDriveSyncTheme
import kotlinx.coroutines.*
import org.junit.Test
import java.io.File
import javax.swing.SwingUtilities
import kotlin.test.*

/** Exercita a posição efetiva das linhas na árvore Compose, com catálogo e relógio controlados. */
class DriveFolderPickerScrollTest {
    /** A pasta salva fica longe do ramo aberto. Mudar seu índice durante a leitura não deve puxar a lista. */
    @Test
    fun `somente a expansao reposiciona a lista durante a navegacao`() {
        SwingUtilities.invokeAndWait {
            val scope = CoroutineScope(Dispatchers.Unconfined + Job())
            val roots = (1..80).map {
                DriveFileSummary("p$it", "Pasta ${it.toString().padStart(2, '0')}",
                    "application/vnd.google-apps.folder", parents = listOf("raiz"))
            }
            val child = roots.first().copy(id = "filha", name = "Documentos", parents = listOf("p5"))
            val catalog = CompletableDeferred<List<DriveFileSummary>>()
            val picker = DriveFolderPickerViewModel(scope, Dispatchers.Unconfined) { parents ->
                when (parents) {
                    null -> catalog.await()
                    listOf("root") -> roots
                    listOf("filha") -> emptyList()
                    else -> listOf(child)
                }
            }
            // O tamanho da imagem raster é fixo. Simulamos o redimensionamento da janela
            // atualizando tanto as restrições da cena quanto o tamanho informado pelo desktop.
            var height by mutableIntStateOf(456)
            val scene = ImageComposeScene(604, 800) {
                val desktop = LocalWindowInfo.current
                val window = remember(desktop) {
                    object : WindowInfo by desktop {
                        override val containerSize get() = IntSize(604, height)
                    }
                }
                CompositionLocalProvider(LocalWindowInfo provides window) {
                    GoDriveSyncTheme(AppStyle.entries.first()) {
                        Column(Modifier.fillMaxSize().padding(horizontal = 86.dp)) {
                            DriveFolderPicker(picker, DriveFolderNode("p60", "Pasta 60", null), true) {}
                        }
                    }
                }
            }
            var frame = 0L

            /** Avança a animação por quadros virtuais sem depender de pausas na máquina de teste. */
            fun render(count: Int = 12) {
                repeat(count) { frame += 80_000_000L; scene.render(frame).close() }
            }

            /** Inclui o popup, que pertence a outra raiz semântica. */
            fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }

            /** Identifica o controle por rótulo, inclusive quando o botão contém só um ícone. */
            fun node(label: String) = nodes().lastOrNull {
                it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == label } == true ||
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
            } ?: error("Controle ausente: $label")

            /** Dispara a ação do controle e aguarda o layout final da lista. */
            fun click(label: String) {
                node(label).config[SemanticsActions.OnClick].action!!.invoke()
                render()
            }

            /** Retorna a área rolável da árvore, excluindo os controles fixos. */
            fun list() = nodes().single { it.config.contains(SemanticsActions.ScrollToIndex) }

            /** Mede a primeira linha pela posição do texto selecionável dentro da lista. */
            fun offset(label: String) = node(label).boundsInRoot.top - list().boundsInRoot.top

            try {
                scene.constraints = Constraints.fixed(604, height)
                render()
                click("Pasta 60")
                assertEquals(0f, offset("Pasta 60"), 1f)
                // Volta manualmente para o início. Expandir acima da seleção altera o índice da pasta 60.
                list().config[SemanticsActions.ScrollToIndex].action!!.invoke(0)
                render()
                val smallHeight = list().boundsInRoot.height
                assertEquals(28f, offset("Pasta 02") - offset("Pasta 01"), 1f)
                click("Expandir Pasta 05")
                assertEquals(0f, offset("Pasta 05"), 1f)
                assertEquals(28f, offset("Documentos"), 1f)
                assertEquals("p5", picker.selectedId)
                click("Recolher Pasta 05")
                assertEquals("p5", picker.selectedId)
                assertEquals(0f, offset("Pasta 05"), 1f)
                click("Expandir Pasta 05")
                click("Pasta 09")
                assertEquals(0f, offset("Pasta 05"), 1f)
                // A lista ganha toda a diferença de altura, sem perder a linha ancorada.
                height = 800
                scene.constraints = Constraints.fixed(604, height)
                render()
                assertEquals(344f, list().boundsInRoot.height - smallHeight, 1f)
                assertEquals(0f, offset("Pasta 05"), 1f)
                val directory = File("build/mappings-ui").apply { mkdirs() }
                scene.render(frame).use { image ->
                    image.encodeToData()!!.use { File(directory, "arvore-800.png").writeBytes(it.bytes) }
                }

                // A roda move a leitura para longe da seleção. O catálogo acrescenta uma irmã
                // acima dela, simulando uma mudança de índice causada por uma resposta tardia.
                scene.sendPointerEvent(PointerEventType.Scroll, Offset(250f, 210f), scrollDelta = Offset(0f, 12f))
                render()
                val visible = descendants(list()).filter { it.boundsInRoot.height > 0f }.mapNotNull {
                    it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
                }
                assertTrue(visible.first() > "Pasta 09", "Pastas após rolar: $visible")
                val anchor = visible[1]
                val before = offset(anchor)
                val last = child.copy(id = "fim", name = "Última subpasta", parents = listOf("p80"))
                catalog.complete(roots + child + child.copy(id = "outra", name = "Arquivos") + last)
                render()
                assertTrue(picker.index.complete)
                assertEquals(before, offset(anchor), 1f)
                // Sem linhas suficientes abaixo, a rolagem deve parar no fim real da lista.
                list().config[SemanticsActions.ScrollToIndex].action!!.invoke(82)
                render()
                click("Expandir Pasta 80")
                assertTrue(offset("Pasta 80") > 0f)
                assertEquals(list().boundsInRoot.bottom, node("Última subpasta").boundsInRoot.bottom, 1f)
            } finally {
                scene.close()
                scope.cancel()
            }
        }
    }

    /** Percorre recursivamente apenas os controles compostos da árvore de acessibilidade. */
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
}
