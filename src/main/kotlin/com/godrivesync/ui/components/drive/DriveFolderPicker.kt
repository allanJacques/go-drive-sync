package com.godrivesync.ui.components.drive

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.godrivesync.ui.components.AppIcons

/** Alinha a lista ao campo na horizontal e divide a folga vertical entre as duas bordas da janela. */
private object FolderPosition : PopupPositionProvider {
    /** Todas as dimensões recebidas pelo posicionador já estão em pixels da janela. */
    override fun calculatePosition(
        anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
    ) = IntOffset(
        anchorBounds.left.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
        ((windowSize.height - popupContentSize.height) / 2).coerceAtLeast(0),
    )
}

/**
 * Campo sem digitação. [value] é a pasta confirmada pelo formulário, com nome salvo como
 * alternativa enquanto o caminho não estiver em memória. O botão Selecionar e o duplo
 * clique confirmam a escolha por [onConfirm] e fecham apenas o seletor.
 */
@Composable
fun DriveFolderPicker(
    model: DriveFolderPickerViewModel,
    value: DriveFolderNode?,
    enabled: Boolean,
    onConfirm: (DriveFolderNode) -> Unit,
) {
    var open by remember(model) { mutableStateOf(false) }
    var width by remember { mutableIntStateOf(0) }
    val path = model.index.path(value?.id).joinToString(" / ") { it.name }
    Text("Pasta no Google Drive", style = MaterialTheme.typography.labelLarge)
    // Box é a âncora do popup. Medimos o campo para manter as bordas alinhadas em qualquer escala.
    Box(Modifier.fillMaxWidth().onSizeChanged { width = it.width }) {
        OutlinedButton(
            onClick = { open = true }, enabled = enabled, shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            contentPadding = PaddingValues(horizontal = 14.dp),
        ) {
            Icon(AppIcons.Folder, null, Modifier.size(20.dp))
            Text(path.ifEmpty { value?.name ?: "Escolher pasta" }, Modifier.weight(1f).padding(horizontal = 10.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(AppIcons.Chevron, if (open) "Recolher seletor" else "Abrir seletor",
                Modifier.size(18.dp).rotate(if (open) -90f else 90f))
        }
        if (open) {
            // O efeito inicia uma única sessão por abertura. Esc, clique fora e troca de tela
            // descartam o rascunho e cancelam as consultas mesmo quando o formulário desaparece.
            DisposableEffect(model) {
                model.open(value?.id)
                onDispose { model.close() }
            }
            // A janela fornece pixels observáveis. Ao redimensionar, a recomposição recalcula
            // a altura em dp e mantém 12 dp de margem acima e abaixo, inclusive sobre o formulário.
            val windowHeight = LocalWindowInfo.current.containerSize.height
            val height = with(LocalDensity.current) { (windowHeight.toDp() - 24.dp).coerceAtLeast(0.dp) }
            Popup(popupPositionProvider = FolderPosition, onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true),
                onPreviewKeyEvent = { event ->
                    // Consumir as duas fases de Esc impede que a segunda feche também o formulário.
                    if (event.key == Key.Escape) {
                        if (event.type == KeyEventType.KeyUp) open = false
                        true
                    } else false
                }) {
                Surface(Modifier.width(with(LocalDensity.current) { width.toDp() }).height(height),
                    shape = MaterialTheme.shapes.medium, shadowElevation = 8.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    DriveFolderTree(model, initialId = value?.id, onCancel = { open = false }, onConfirm = {
                        onConfirm(it)
                        open = false
                    })
                }
            }
        }
    }
}

/** Linha da lista plana. A profundidade determina o recuo visual de cada pasta. */
private data class FolderRow(val folder: DriveFolderNode, val depth: Int)

/** Percorre somente ramos expandidos em ordem de exibição, sem recursão na pilha da JVM. */
private fun FolderIndex.visibleRows(expanded: Set<String>): List<FolderRow> = buildList {
    val stack = ArrayDeque(listOf(FolderRow(myDrive, 0)))
    while (stack.isNotEmpty()) {
        val row = stack.removeLast()
        add(row)
        if (row.folder.id in expanded) {
            children[row.folder.id].orEmpty().asReversed().forEach { stack.addLast(FolderRow(it, row.depth + 1)) }
        }
    }
}

/** Uma intenção de rolagem por abertura ou clique. O ID continua estável quando entram novas linhas. */
private class FolderScroll(val id: String, val initial: Boolean = false)

/**
 * Árvore com cabeçalho e rodapé fixos. [initialId] localiza uma vez a pasta salva na edição.
 * [onCancel] descarta a escolha e [onConfirm] entrega a pasta selecionada ao formulário.
 */
@Composable
fun DriveFolderTree(
    model: DriveFolderPickerViewModel,
    initialId: String?,
    onCancel: () -> Unit,
    onConfirm: (DriveFolderNode) -> Unit,
) {
    val index = model.index
    val path = index.path(model.selectedId)
    val current = path.lastOrNull()
    // A lista de linhas só muda quando chegam dados ou uma seta abre/fecha um ramo.
    val rows = remember(index, model.expanded) { index.visibleRows(model.expanded) }
    val scroll = rememberLazyListState()
    var request by remember(model) { mutableStateOf(initialId?.let { FolderScroll(it, initial = true) }) }
    // O catálogo pode deslocar a seleção para outro índice. Só uma intenção pendente
    // autoriza rolar. A animação do LazyColumn cede à roda do mouse e ao arraste manual.
    val target = request
    if (target != null) {
        val position = rows.indexOfFirst { it.folder.id == target.id }
        LaunchedEffect(target, position >= 0) {
            if (position < 0) return@LaunchedEffect
            try {
                if (!target.initial) {
                    scroll.animateScrollToItem(position)
                } else if (!scroll.isScrollInProgress && !scroll.canScrollBackward &&
                    scroll.layoutInfo.visibleItemsInfo.none { it.index == position }) {
                    // Se o usuário já saiu do início enquanto o Drive respondia, respeitamos a leitura.
                    scroll.scrollToItem(position)
                }
            } finally {
                if (request === target) request = null
            }
        }
    }

    /** Navegar pelo caminho é uma ação explícita, inclusive quando o ancestral saiu de vista. */
    fun navigate(folder: DriveFolderNode) {
        model.select(folder.id)
        request = FolderScroll(folder.id)
    }

    /** O duplo clique pode chegar sem um clique simples prévio. Confirma o ID da própria linha. */
    fun confirm(id: String) {
        val latest = model.index
        if (myDrive.id !in latest.children) return
        val folder = latest.nodes[id] ?: return
        model.select(id)
        onConfirm(folder)
    }

    Column(Modifier.fillMaxSize().padding(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton({ path.getOrNull(path.lastIndex - 1)?.let(::navigate) }, enabled = path.size > 1) {
                Icon(AppIcons.ArrowRight, "Voltar à pasta pai", Modifier.rotate(180f).size(18.dp))
            }
            // O caminho fica rolável para acomodar nomes extensos e árvores profundas.
            val trail = rememberScrollState()
            LaunchedEffect(path, trail.maxValue) { trail.scrollTo(trail.maxValue) }
            Row(Modifier.weight(1f).horizontalScroll(trail), verticalAlignment = Alignment.CenterVertically) {
                if (path.isEmpty()) Text("Escolha uma pasta", style = MaterialTheme.typography.labelLarge)
                path.forEachIndexed { position, folder ->
                    if (position > 0) Icon(AppIcons.Chevron, null, Modifier.size(14.dp))
                    Text(folder.name, Modifier.clickable { navigate(folder) }.padding(5.dp),
                        style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
            IconButton(model::refresh) { Icon(AppIcons.Sync, "Atualizar pastas", Modifier.size(19.dp)) }
        }
        // Mantemos a mesma altura ao terminar a consulta para não deslocar as linhas já visíveis.
        if (!index.complete && model.error == null) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        else HorizontalDivider(thickness = 2.dp)
        // Como num JScrollPane, a barra compartilha a posição da lista. LazyColumn compõe
        // as linhas à medida que entram na área disponível entre o cabeçalho e os botões.
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize().padding(end = 10.dp), state = scroll) {
                items(rows, key = { it.folder.id }) { row ->
                    val id = row.folder.id
                    FolderLine(row, model, onToggle = {
                        model.toggle(id)
                        // Recolher mantém a posição. Expandir coloca o pai no topo até o limite da lista.
                        request = if (id in model.expanded) FolderScroll(id) else null
                    }, onSelect = {
                        request = null
                        model.select(id)
                    }, onDoubleClick = { confirm(id) })
                }
                if (index.children[myDrive.id]?.isEmpty() == true) item {
                    Text("Nenhuma subpasta em Meu Drive.", Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
        model.error?.let { message ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(message, Modifier.weight(1f), color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
                TextButton(model::refresh) { Text("Tentar novamente") }
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            OutlinedButton(onCancel) { Text("Cancelar") }
            Button({ current?.let { confirm(it.id) } }, enabled = current != null && myDrive.id in index.children) {
                Text("Selecionar")
            }
        }
    }
}

/** A seta controla o ramo. Nome e ícone compartilham o clique simples e o duplo clique. */
@Composable
private fun FolderLine(
    row: FolderRow, model: DriveFolderPickerViewModel,
    onToggle: () -> Unit, onSelect: () -> Unit, onDoubleClick: () -> Unit,
) {
    val folder = row.folder
    val selected = folder.id == model.selectedId
    val expanded = folder.id in model.expanded
    val children = model.index.children[folder.id]
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.small, color = if (selected) colors.secondaryContainer else colors.surface) {
        Row(Modifier.fillMaxWidth().padding(start = (row.depth.coerceAtMost(10) * 12).dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                if (children == null && model.error == null) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                } else if (!children.isNullOrEmpty()) {
                    IconButton(onToggle) {
                        val action = if (expanded) "Recolher" else "Expandir"
                        Icon(AppIcons.Chevron, "$action ${folder.name}", Modifier.size(17.dp).rotate(if (expanded) 90f else 0f))
                    }
                }
            }
            // O Compose distingue os gestos na mesma linha. Mantemos o estado de seleção
            // acessível aos leitores de tela e deixamos a seta fora dessa área de clique.
            Row(Modifier.weight(1f).heightIn(min = 28.dp)
                .semantics { this.selected = selected }
                .combinedClickable(onClick = onSelect, onDoubleClick = onDoubleClick),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(AppIcons.Folder, null, Modifier.size(18.dp))
                Text(folder.name, Modifier.weight(1f).padding(horizontal = 5.dp), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                if (selected) Icon(AppIcons.Check, null, Modifier.padding(end = 10.dp).size(17.dp))
            }
        }
    }
}
