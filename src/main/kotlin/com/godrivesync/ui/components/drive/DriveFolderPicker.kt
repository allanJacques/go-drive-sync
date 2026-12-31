package com.godrivesync.ui.components.drive

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.godrivesync.ui.components.AppIcons

/** Ancora a lista sob o campo e a desloca para dentro da janela quando faltar espaço. */
private object FolderPosition : PopupPositionProvider {
    /** Todas as dimensões recebidas pelo posicionador já estão em pixels da janela. */
    override fun calculatePosition(
        anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
    ) = IntOffset(
        anchorBounds.left.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
        anchorBounds.bottom.coerceAtMost((windowSize.height - popupContentSize.height).coerceAtLeast(0)),
    )
}

/**
 * Campo sem digitação. [value] é a pasta confirmada pelo formulário, com nome salvo como
 * alternativa enquanto o caminho não estiver em memória. Só Selecionar dispara [onConfirm].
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
    var bottom by remember { mutableIntStateOf(0) }
    val windowHeight = LocalWindowInfo.current.containerSize.height
    val path = model.index.path(value?.id).joinToString(" / ") { it.name }
    Text("Pasta no Google Drive", style = MaterialTheme.typography.labelLarge)
    // Box é a âncora do popup. Medimos o campo para manter as bordas alinhadas em qualquer escala.
    Box(Modifier.fillMaxWidth().onGloballyPositioned {
        width = it.size.width
        bottom = it.boundsInWindow().bottom.toInt()
    }) {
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
            // Em janelas compactas reduzimos a lista antes de deslocar o popup sobre a âncora.
            val height = with(LocalDensity.current) { ((windowHeight - bottom).toDp() - 8.dp).coerceIn(242.dp, 352.dp) }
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
                    DriveFolderTree(model, onCancel = { open = false }, onConfirm = {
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

/** Árvore reutilizável com navegação pelo caminho, lista rolável e confirmação explícita. */
@Composable
fun DriveFolderTree(model: DriveFolderPickerViewModel, onCancel: () -> Unit, onConfirm: (DriveFolderNode) -> Unit) {
    val index = model.index
    val path = index.path(model.selectedId)
    val current = path.lastOrNull()
    // A lista de linhas só muda quando chegam dados ou uma seta abre/fecha um ramo.
    val rows = remember(index, model.expanded) { index.visibleRows(model.expanded) }
    val scroll = rememberLazyListState()
    val selectedRow = rows.indexOfFirst { it.folder.id == model.selectedId }
    // Na edição a seleção pode aparecer apenas ao final da consulta em segundo plano.
    LaunchedEffect(model.selectedId, selectedRow) {
        if (selectedRow >= 0 && scroll.layoutInfo.visibleItemsInfo.none { it.index == selectedRow }) {
            scroll.scrollToItem(selectedRow)
        }
    }
    Column(Modifier.fillMaxSize().padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton({ path.dropLast(1).lastOrNull()?.let { model.select(it.id) } }, enabled = path.size > 1) {
                Icon(AppIcons.ArrowRight, "Voltar à pasta pai", Modifier.rotate(180f).size(18.dp))
            }
            // O caminho fica rolável para acomodar nomes extensos e árvores profundas.
            val trail = rememberScrollState()
            LaunchedEffect(path, trail.maxValue) { trail.scrollTo(trail.maxValue) }
            Row(Modifier.weight(1f).horizontalScroll(trail), verticalAlignment = Alignment.CenterVertically) {
                if (path.isEmpty()) Text("Escolha uma pasta", style = MaterialTheme.typography.labelLarge)
                path.forEachIndexed { position, folder ->
                    if (position > 0) Icon(AppIcons.Chevron, null, Modifier.size(14.dp))
                    Text(folder.name, Modifier.clickable { model.select(folder.id) }.padding(5.dp),
                        style = MaterialTheme.typography.labelLarge, maxLines = 1)
                }
            }
            IconButton(model::refresh) { Icon(AppIcons.Sync, "Atualizar pastas", Modifier.size(19.dp)) }
        }
        if (!index.complete && model.error == null) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        else HorizontalDivider()
        // Como num JScrollPane, a barra compartilha a posição da lista. LazyColumn compõe
        // as linhas à medida que entram na área disponível entre o cabeçalho e os botões.
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize().padding(end = 10.dp), state = scroll) {
                items(rows, key = { it.folder.id }) { row -> FolderLine(row, model) }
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
            Button({ current?.let(onConfirm) }, enabled = current != null && myDrive.id in index.children) {
                Text("Selecionar")
            }
        }
    }
}

/** Separa clique na seta e seleção da linha. As folhas reservam o mesmo espaço para alinhar os ícones. */
@Composable
private fun FolderLine(row: FolderRow, model: DriveFolderPickerViewModel) {
    val folder = row.folder
    val selected = folder.id == model.selectedId
    val expanded = folder.id in model.expanded
    val children = model.index.children[folder.id]
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.small, color = if (selected) colors.secondaryContainer else colors.surface) {
        Row(Modifier.fillMaxWidth().padding(start = (row.depth.coerceAtMost(10) * 16).dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                if (children == null && model.error == null) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                } else if (!children.isNullOrEmpty()) {
                    IconButton({ model.toggle(folder.id) }) {
                        val action = if (expanded) "Recolher" else "Expandir"
                        Icon(AppIcons.Chevron, "$action ${folder.name}", Modifier.size(17.dp).rotate(if (expanded) 90f else 0f))
                    }
                }
            }
            Row(Modifier.weight(1f).heightIn(min = 36.dp).selectable(selected) { model.select(folder.id) },
                verticalAlignment = Alignment.CenterVertically) {
                Icon(AppIcons.Folder, null, Modifier.size(18.dp))
                Text(folder.name, Modifier.weight(1f).padding(horizontal = 8.dp), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                if (selected) Icon(AppIcons.Check, null, Modifier.padding(end = 10.dp).size(17.dp))
            }
        }
    }
}
