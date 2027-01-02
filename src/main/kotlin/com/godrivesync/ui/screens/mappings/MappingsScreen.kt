package com.godrivesync.ui.screens.mappings

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.godrivesync.data.models.FolderMapping
import com.godrivesync.data.models.SyncDirection
import com.godrivesync.ui.components.AppPanel
import com.godrivesync.ui.components.drive.DriveFolderNode
import com.godrivesync.ui.components.drive.DriveFolderPicker
import com.godrivesync.ui.components.drive.DriveFolderPickerViewModel
import com.godrivesync.ui.components.local.LocalFolderChooser
import com.godrivesync.ui.components.local.LocalFolderPicker
import com.godrivesync.ui.components.local.NativeLocalFolderChooser

/**
 * Desenha os vínculos da conta indicada pelo cabeçalho do App. A rolagem da lista pertence ao painel pai.
 * Os callbacks comunicam intenções da interface. [onSync] recebe conta e vínculo quando há motor disponível.
 * [syncBusy] evita iniciar outra rodada. [syncMappingId] bloqueia edição e remoção do vínculo em uso.
 * [localFolderChooser] abre o diálogo nativo da pasta local; os testes injetam uma escolha simulada.
 */
@Composable
fun MappingsScreen(
    state: MappingsState,
    picker: DriveFolderPickerViewModel,
    onReload: () -> Unit,
    onDialog: (MappingDialog?) -> Unit,
    onSave: (MappingFields) -> Unit,
    onRemove: () -> Unit,
    onSync: ((Int, Int) -> Unit)? = null,
    localFolderChooser: LocalFolderChooser = NativeLocalFolderChooser,
    syncBusy: Boolean = false,
    syncMappingId: Int? = null,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.items == null) {
            if (state.error == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Carregando mapeamentos…")
            } else {
                Text(state.error, color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = onReload) { Text("Tentar novamente") }
            }
        } else {
            Button(onClick = { onDialog(MappingDialog.Form(null)) }) { Text("+ Novo mapeamento") }
            if (state.items.isEmpty()) Text("Nenhum mapeamento cadastrado para esta conta.")
            if (state.items.isNotEmpty() && onSync == null) {
                Text("A sincronização manual estará disponível quando o motor de sincronização estiver integrado.",
                    style = MaterialTheme.typography.bodySmall)
            }
            state.items.forEach { mapping ->
                key(mapping.id) {
                    MappingCard(mapping, onDialog, onSync, syncBusy || state.busy,
                        syncBusy && mapping.id == syncMappingId)
                }
            }
        }
    }

    // O diálogo existe enquanto o estado o identifica. Fechar remove também os campos lembrados por remember.
    when (val dialog = state.dialog) {
        is MappingDialog.Form -> MappingForm(dialog.original, state, picker, localFolderChooser, { onDialog(null) }, onSave)
        is MappingDialog.Remove -> AlertDialog(
            onDismissRequest = { onDialog(null) },
            title = { Text("Remover mapeamento?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(dialog.mapping.driveFolderName, style = MaterialTheme.typography.titleMedium)
                    Text(dialog.mapping.localFolderPath)
                    Text("Seus arquivos e o histórico de transferências serão preservados.")
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                Button(onClick = onRemove, enabled = !state.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
                    Text(if (state.busy) "Removendo…" else "Remover")
                }
            },
            dismissButton = { OutlinedButton({ onDialog(null) }, enabled = !state.busy) { Text("Cancelar") } },
        )
        null -> Unit
    }
}

/** Agrupa origem, destino e ações do vínculo; FlowRow quebra a linha de botões nas janelas menores. */
@Composable
private fun MappingCard(
    mapping: FolderMapping, onDialog: (MappingDialog) -> Unit, onSync: ((Int, Int) -> Unit)?,
    busy: Boolean, syncing: Boolean,
) {
    AppPanel(Modifier.fillMaxWidth(), inset = true, spacing = 6.dp) {
        Text(mapping.driveFolderName, style = MaterialTheme.typography.titleMedium)
        Text("→ " + mapping.localFolderPath)
        val direction = mapping.syncDirection.label
        Text(if (mapping.enabled) direction else "$direction · Pausado", style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            OutlinedButton({ onDialog(MappingDialog.Form(mapping)) }, enabled = !syncing) { Text("Editar") }
            TextButton({ onDialog(MappingDialog.Remove(mapping)) }, enabled = !syncing) { Text("✕ Remover") }
            OutlinedButton(onClick = { onSync?.invoke(mapping.accountId, requireNotNull(mapping.id)) },
                enabled = !busy && mapping.enabled && onSync != null && mapping.id != null) {
                Text(if (syncing) "Sincronizando…" else "Sincronizar agora")
            }
        }
    }
}

/** Rótulo compartilhado pelo cartão e pelo formulário. Os nomes gravados no H2 continuam estáveis. */
private val SyncDirection.label: String
    get() = when (this) {
        SyncDirection.BIDIRECTIONAL -> "↕ Bidirecional"
        SyncDirection.DOWNLOAD_ONLY -> "↓ Somente download"
    }

/**
 * Exibe uma opção por direção. O formulário guarda [selected] e recebe a escolha em [onSelect].
 * Como em um ButtonGroup do Swing, só uma opção fica marcada. Aqui a recomposição deriva
 * as duas marcas do mesmo valor, e [enabled] bloqueia o grupo durante a gravação.
 */
@Composable
private fun DirectionPicker(selected: SyncDirection, enabled: Boolean, onSelect: (SyncDirection) -> Unit) {
    Column(Modifier.selectableGroup()) {
        Text("Direção de sincronização", style = MaterialTheme.typography.labelLarge)
        for (direction in SyncDirection.entries) {
            val checked = direction == selected
            // A linha inteira recebe foco e cliques. O botão sem callback evita uma segunda
            // ação de acessibilidade para a mesma escolha e inclui o texto na área clicável.
            Row(
                Modifier.fillMaxWidth().selectable(checked, enabled, Role.RadioButton) { onSelect(direction) }
                    .heightIn(min = 48.dp).padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                RadioButton(selected = checked, onClick = null, enabled = enabled)
                Column {
                    Text(direction.label, style = MaterialTheme.typography.titleSmall,
                        color = if (checked && enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    val description = when (direction) {
                        SyncDirection.BIDIRECTIONAL -> "Baixa do Drive e envia alterações locais."
                        SyncDirection.DOWNLOAD_ONLY -> "Baixa do Drive sem enviar alterações locais."
                    }
                    Text(description, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** Edita um rascunho em memória. Falhas mantêm os campos preenchidos e Cancelar descarta a edição. */
@Composable
private fun MappingForm(
    original: FolderMapping?, state: MappingsState, picker: DriveFolderPickerViewModel,
    localFolderChooser: LocalFolderChooser, onCancel: () -> Unit, onSave: (MappingFields) -> Unit,
) {
    // remember conserva o texto entre teclas e trocas de tema. Nenhuma digitação grava no H2.
    var folder by remember(original) {
        mutableStateOf(original?.let { DriveFolderNode(it.driveFolderId, it.driveFolderName, null) })
    }
    var path by remember(original) { mutableStateOf(original?.localFolderPath.orEmpty()) }
    // Uma falha de validação recompõe o diálogo sem reiniciar a seleção. Reabrir lê o valor salvo.
    var direction by remember(original) { mutableStateOf(original?.syncDirection ?: SyncDirection.BIDIRECTIONAL) }
    AlertDialog(
        onDismissRequest = onCancel,
        modifier = Modifier.width(480.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text(if (original == null) "Novo mapeamento" else "Editar mapeamento") },
        text = {
            val scroll = rememberScrollState()
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // Em janelas baixas, só os campos rolam. A mensagem de erro e as ações permanecem visíveis.
                Box(Modifier.weight(1f, fill = false)) {
                    Column(Modifier.padding(end = 12.dp).verticalScroll(scroll),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        // A confirmação troca ID e nome juntos. O caminho local pertence ao formulário.
                        DriveFolderPicker(picker, folder, enabled = !state.busy) { folder = it }
                        OutlinedTextField(folder?.id.orEmpty(), {}, Modifier.fillMaxWidth(), enabled = false,
                            singleLine = true, label = { Text("ID da pasta no Drive") })
                        // O mesmo estado path alimenta digitação manual e o retorno do diálogo nativo.
                        LocalFolderPicker(path, { path = it }, enabled = !state.busy, chooser = localFolderChooser)
                        DirectionPicker(direction, enabled = !state.busy) { direction = it }
                    }
                    // A barra acompanha a altura medida dos campos sem esticar o diálogo em telas grandes.
                    VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.matchParentSize().wrapContentWidth(Alignment.End))
                }
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button({ folder?.let { onSave(MappingFields(it.id, it.name, path, direction)) } },
                enabled = !state.busy && folder != null) {
                Text(if (state.busy) "Salvando…" else "Salvar")
            }
        },
        dismissButton = { OutlinedButton(onCancel, enabled = !state.busy) { Text("Cancelar") } },
    )
}
