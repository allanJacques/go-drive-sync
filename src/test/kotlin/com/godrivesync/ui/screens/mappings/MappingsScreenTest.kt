package com.godrivesync.ui.screens.mappings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.*
import com.godrivesync.data.models.FolderMapping
import com.godrivesync.data.models.SyncDirection
import com.godrivesync.drive.api.DriveFileSummary
import com.godrivesync.drive.sync.SyncPhase
import com.godrivesync.drive.sync.SyncProgress
import com.godrivesync.ui.screens.sync.SyncStatus
import com.godrivesync.ui.components.drive.DriveFolderPickerViewModel
import com.godrivesync.ui.components.local.LocalFolderChooser
import com.godrivesync.ui.theme.AppStyle
import com.godrivesync.ui.theme.GoDriveSyncTheme
import java.io.File
import javax.swing.SwingUtilities
import kotlin.test.*
import kotlinx.coroutines.*
import org.junit.Test

/** Exercita botões e diálogos pelo Compose raster nos sete temas e nos dois tamanhos de painel do App. */
class MappingsScreenTest {
    /** Renderiza cada estado e aciona os controles sem banco, arquivos reais ou conta do Drive. */
    @Test
    fun `estados e acoes identificam o vinculo correto`() {
        SwingUtilities.invokeAndWait {
            val first = FolderMapping(5, "pasta", "Projetos", "/tmp/projetos", id = 12)
            val second = first.copy(id = 13, driveFolderName = "Fotos", syncDirection = SyncDirection.DOWNLOAD_ONLY)
            for (style in AppStyle.entries) for ((width, height) in listOf(604 to 456, 824 to 616)) {
                val state = mutableStateOf(MappingsState(accountId = 5))
                var sync: Pair<Int, Int>? = null
                val available = mutableStateOf(false)
                val running = mutableStateOf(false)
                var retries = 0
                var saved: MappingFields? = null
                var removals = 0
                var chosenPath: String? = null
                var chooserCalls = 0
                var chooserInitial: String? = null
                // O seletor nativo é substituído por uma lambda: o teste não abre janela do SO.
                val localChooser = LocalFolderChooser { initial ->
                    chooserCalls++
                    chooserInitial = initial
                    chosenPath
                }
                val ready = MappingsState(5, listOf(first, second))
                val scope = CoroutineScope(Dispatchers.Unconfined + Job())
                val projects = DriveFileSummary("proj", "Projetos", "application/vnd.google-apps.folder", parents = listOf("raiz"))
                val leaf = projects.copy(id = "final", name = "Relatórios", parents = listOf("proj"))
                var fail = false
                var empty = false
                val picker = DriveFolderPickerViewModel(scope, Dispatchers.Unconfined) { parents ->
                    if (fail) error("Falha simulada")
                    if (empty) return@DriveFolderPickerViewModel emptyList()
                    when (parents) {
                        listOf("root") -> listOf(projects)
                        listOf("proj") -> listOf(leaf)
                        else -> listOf(projects, leaf)
                    }
                }
                val scene = ImageComposeScene(width, height) {
                    GoDriveSyncTheme(style) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            MappingsScreen(state.value, picker, { retries++ }, { state.value = state.value.copy(dialog = it) },
                                { saved = it }, { removals++ }, if (available.value) { account, id -> sync = account to id } else null,
                                localChooser, running.value, if (running.value) second.id else null)
                        }
                    }
                }
                var frame = 0L
                /** Compõe também os popups e encontra o último botão ou texto com o rótulo solicitado. */
                fun node(label: String): SemanticsNode {
                    repeat(3) { frame += 100_000_000L; scene.render(frame).close() }
                    return scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.last {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == label } == true ||
                            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                    }
                }
                /** Invoca o mesmo callback semântico que o botão oferece à acessibilidade. */
                fun click(label: String) { node(label).config[SemanticsActions.OnClick].action!!.invoke() }
                /** Rola os campos do diálogo até a última opção, inclusive no painel menor. */
                fun showDirections() {
                    val scroll = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                        .last { it.config.contains(SemanticsActions.ScrollBy) }
                    scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 2_000f)
                    val download = node("↓ Somente download")
                    assertEquals(Role.RadioButton, download.config[SemanticsProperties.Role])
                    assertTrue(download.boundsInWindow.height > 0f)
                }
                /** Simula [count] cliques no ícone ou no texto, sem chamar o callback diretamente. */
                fun mouseClick(label: String, onIcon: Boolean, count: Int = 1) {
                    val bounds = node(label).boundsInWindow
                    // Nesta cena de densidade 1, o ponto a 9 px da esquerda alcança o ícone ou o botão de opção.
                    val position = bounds.center.copy(x = bounds.left + if (onIcon) 9f else 40f)
                    repeat(count) {
                        scene.sendPointerEvent(PointerEventType.Press, position, timeMillis = frame / 1_000_000,
                            button = PointerButton.Primary)
                        scene.sendPointerEvent(PointerEventType.Release, position, timeMillis = frame / 1_000_000 + 20,
                            button = PointerButton.Primary)
                        frame += 100_000_000L
                        scene.render(frame).close()
                    }
                }
                try {
                    node("Carregando mapeamentos…")
                    state.value = MappingsState(error = "Erro de leitura")
                    click("Tentar novamente")
                    assertEquals(1, retries)
                    state.value = ready.copy(items = emptyList())
                    node("Nenhum mapeamento cadastrado para esta conta.")
                    click("+ Novo mapeamento")
                    node("Novo mapeamento")
                    assertTrue(node("↕ Bidirecional").config[SemanticsProperties.Selected])
                    assertTrue(node("Salvar").boundsInRoot.height > 0f)
                    assertTrue(node("Salvar").config.contains(SemanticsProperties.Disabled))
                    click("Escolher pasta")
                    assertTrue(node("Selecionar").config.contains(SemanticsProperties.Disabled))
                    click("Expandir Projetos")
                    assertEquals("proj", picker.selectedId)
                    assertTrue(node("Projetos").config[SemanticsProperties.Selected])
                    assertFalse(node("Selecionar").config.contains(SemanticsProperties.Disabled))
                    click("Relatórios")
                    assertEquals("final", picker.selectedId)
                    assertTrue(node("Selecionar").boundsInRoot.height > 0f)
                    // Evidência visual local, como no teste de login. O diretório build é ignorado pelo Git.
                    val directory = File("build/mappings-ui").apply { mkdirs() }
                    scene.render(frame).use { image ->
                        image.encodeToData()!!.use { File(directory, "${style.id}-$width.png").writeBytes(it.bytes) }
                    }
                    assertTrue(scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.none {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Expandir Relatórios") == true
                    })
                    click("Voltar à pasta pai")
                    assertEquals("proj", picker.selectedId)
                    click("Relatórios")
                    click("Selecionar")
                    node("Meu Drive / Projetos / Relatórios")
                    assertFalse(node("Salvar").config.contains(SemanticsProperties.Disabled))
                    assertTrue(scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.any {
                        it.config.getOrNull(SemanticsProperties.EditableText)?.text == "final" &&
                            it.config.contains(SemanticsProperties.Disabled)
                    })
                    chosenPath = null
                    click("Escolher pasta local")
                    assertEquals(1, chooserCalls)
                    assertEquals("", chooserInitial)
                    chosenPath = "/tmp/projetos"
                    click("Escolher pasta local")
                    assertEquals(2, chooserCalls)
                    assertEquals("", chooserInitial)
                    showDirections()
                    mouseClick("↓ Somente download", onIcon = false)
                    assertFalse(node("↕ Bidirecional").config[SemanticsProperties.Selected])
                    assertTrue(node("↓ Somente download").config[SemanticsProperties.Selected])
                    scene.render(frame).use { image ->
                        image.encodeToData()!!.use { File(directory, "direcao-${style.id}-$width.png").writeBytes(it.bytes) }
                    }
                    click("Salvar")
                    assertEquals(MappingFields("final", "Relatórios", "/tmp/projetos", SyncDirection.DOWNLOAD_ONLY), saved)
                    state.value = state.value.copy(busy = true)
                    assertTrue(node("↕ Bidirecional").config.contains(SemanticsProperties.Disabled))
                    state.value = state.value.copy(busy = false, error = "Erro ao salvar")
                    assertTrue(node("Erro ao salvar").boundsInWindow.height > 0f)
                    assertTrue(node("↓ Somente download").config[SemanticsProperties.Selected])
                    click("Cancelar")
                    assertNull(state.value.dialog)
                    state.value = ready
                    node("↕ Bidirecional")
                    node("↓ Somente download")
                    assertTrue(node("Sincronizar agora").config.contains(SemanticsProperties.Disabled))
                    available.value = true
                    state.value = ready.copy(items = listOf(second.copy(enabled = false)))
                    assertTrue(node("Sincronizar agora").config.contains(SemanticsProperties.Disabled))
                    state.value = ready
                    running.value = true
                    assertTrue(node("Sincronizando…").config.contains(SemanticsProperties.Disabled))
                    assertTrue(node("Editar").config.contains(SemanticsProperties.Disabled))
                    assertTrue(node("✕ Remover").config.contains(SemanticsProperties.Disabled))
                    running.value = false
                    click("Sincronizar agora")
                    assertEquals(5 to 13, sync)
                    click("Editar")
                    assertEquals(MappingDialog.Form(second), state.value.dialog)
                    assertTrue(node("↓ Somente download").config[SemanticsProperties.Selected])
                    showDirections()
                    mouseClick("↕ Bidirecional", onIcon = true)
                    assertTrue(node("↕ Bidirecional").config[SemanticsProperties.Selected])
                    click("Cancelar")
                    click("Editar")
                    assertTrue(node("↓ Somente download").config[SemanticsProperties.Selected])
                    // Cancelar o diálogo nativo mantém o caminho salvo que já estava no campo.
                    chosenPath = null
                    click("Escolher pasta local")
                    assertEquals(3, chooserCalls)
                    assertEquals(second.localFolderPath, chooserInitial)
                    click("Fotos")
                    click("Relatórios")
                    click("Cancelar")
                    click("Salvar")
                    val unchanged = MappingFields("pasta", "Fotos", second.localFolderPath, SyncDirection.DOWNLOAD_ONLY)
                    assertEquals(unchanged, saved)
                    click("Fotos")
                    mouseClick("Projetos", onIcon = true, count = 2)
                    node("Meu Drive / Projetos")
                    assertNull(picker.selectedId)
                    assertEquals(MappingDialog.Form(second), state.value.dialog)
                    click("Meu Drive / Projetos")
                    mouseClick("Relatórios", onIcon = false, count = 2)
                    node("Meu Drive / Projetos / Relatórios")
                    assertNull(picker.selectedId)
                    assertEquals(MappingDialog.Form(second), state.value.dialog)
                    assertEquals(unchanged, saved)
                    click("Salvar")
                    assertEquals(unchanged.copy(driveId = "final", name = "Relatórios"), saved)
                    click("Meu Drive / Projetos / Relatórios")
                    fail = true
                    click("Atualizar pastas")
                    node("Não foi possível carregar todas as pastas.")
                    fail = false
                    empty = true
                    click("Tentar novamente")
                    node("Nenhuma subpasta em Meu Drive.")
                    click("Meu Drive")
                    node("Selecionar")
                    pressEscape(scene)
                    node("Relatórios")
                    assertNull(picker.selectedId)
                    assertEquals(MappingDialog.Form(second), state.value.dialog)
                    showDirections()
                    click("↕ Bidirecional")
                    click("Salvar")
                    assertEquals(SyncDirection.BIDIRECTIONAL, saved?.syncDirection)
                    click("Cancelar")
                    click("✕ Remover")
                    assertEquals(MappingDialog.Remove(second), state.value.dialog)
                    node("Remover mapeamento?")
                    assertEquals(0, removals)
                    click("Remover")
                    assertEquals(1, removals)
                } finally {
                    scene.close()
                    scope.cancel()
                }
            }
        }
    }

    /** Compõe os estados do rodapé na largura mínima e padrão, com cancelamento e conclusão parcial. */
    @Test
    fun progressInAllThemes() {
        SwingUtilities.invokeAndWait {
            for (style in AppStyle.entries) for (width in listOf(900, 1120)) {
                val progress = mutableStateOf(SyncProgress())
                var cancelled = false
                val scene = ImageComposeScene(width, 64) {
                    GoDriveSyncTheme(style) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                            SyncStatus(progress.value, { cancelled = true }, Modifier.weight(1f))
                            Spacer(Modifier.width(164.dp))
                        }
                    }
                }
                var time = 0L
                /** Identifica o texto efetivamente composto após atualizar a fotografia observada. */
                fun visible(label: String): SemanticsNode {
                    repeat(3) { time += 100_000_000L; scene.render(time).close() }
                    return scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.first {
                        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text.contains(label) } == true
                    }.also { assertTrue(it.boundsInWindow.height > 0f) }
                }
                try {
                    visible("Nenhuma sincronização")
                    progress.value = SyncProgress(SyncPhase.COMPARING)
                    visible("Comparando")
                    progress.value = SyncProgress(SyncPhase.RUNNING, total = 4, completed = 3)
                    visible("3 de 4 · 75%")
                    visible("Cancelar").config[SemanticsActions.OnClick].action!!.invoke()
                    assertTrue(cancelled)
                    progress.value = progress.value.copy(phase = SyncPhase.CANCELLED)
                    visible("cancelada")
                    progress.value = progress.value.copy(phase = SyncPhase.FAILED)
                    visible("Falha na sincronização")
                    progress.value = SyncProgress(SyncPhase.COMPLETED, total = 4, completed = 4)
                    visible("concluída")
                    progress.value = progress.value.copy(failed = 1, skipped = 2)
                    visible("Falhas 1 · Ignorados 2")
                    progress.value = SyncProgress(SyncPhase.COMPLETED)
                    visible("Nenhuma operação pendente")
                } finally {
                    scene.close()
                }
            }
        }
    }

    /** Restringe a fábrica interna de eventos sintéticos do Compose ao teste de teclado sem janela. */
    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    private fun pressEscape(scene: ImageComposeScene) {
        scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyDown))
        scene.sendKeyEvent(KeyEvent(Key.Escape, KeyEventType.KeyUp))
    }

    /** Percorre a árvore de semântica incluindo os descendentes de cada raiz de diálogo. */
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
}
