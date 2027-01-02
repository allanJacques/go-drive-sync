package com.godrivesync

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.godrivesync.ui.components.drive.DriveFolderTreeCache
import com.godrivesync.ui.components.AppPanel
import com.godrivesync.ui.components.Sidebar
import com.godrivesync.ui.components.AppIcons
import com.godrivesync.ui.navigation.AppDestination
import com.godrivesync.ui.screens.mappings.MappingsViewModel
import com.godrivesync.ui.screens.sync.ManualSync
import com.godrivesync.ui.screens.sync.SyncStatus
import com.godrivesync.drive.sync.SyncPhase
import com.godrivesync.drive.sync.SyncProgress
import com.godrivesync.ui.screens.mappings.MappingsScreen
import com.godrivesync.ui.screens.mappings.MappingsState
import com.godrivesync.ui.screens.DestinationScreen
import com.godrivesync.ui.screens.accounts.AccountsScreen
import com.godrivesync.ui.screens.accounts.AccountsViewModel
import com.godrivesync.ui.screens.login.LoginViewModel
import com.godrivesync.ui.theme.AppStyle
import com.godrivesync.ui.theme.GoDriveSyncTheme
import com.godrivesync.ui.theme.LocalAppPalette

/**
 * Descreve a raiz da interface: cabeçalho, sidebar, conteúdo e rodapé.
 * @Composable indica participação na árvore Compose; isto não cria um JPanel retornável.
 * O Compose pode reexecutar trechos desta função quando o estado observado mudar.
 * @param style tema controlado pelo Main, que também cuida da persistência.
 * @param onStyleChange callback que solicita ao pai uma mudança de tema.
 * @param login dono do estado de todas as contas; seleção de mapeamentos é somente contexto visual.
 * @param accounts coordena confirmação de saída e preferência sobre a mesma lista do login.
 * @param mappings coordena consultas e alterações dos vínculos no H2.
 * @param folders mantém a árvore separada por conta durante a sessão.
 * @param sync coordena o botão de cada mapeamento e o progresso compartilhado na janela.
 * @param icon imagem já carregada; null simplesmente omite a marca do cabeçalho.
 * @param themeSaveFailed informa que a aplicação visual ocorreu, mas a gravação falhou.
 * @param onRetryThemeSave solicita nova tentativa de persistência ao pai.
 */
@Composable
fun App(
    style: AppStyle,
    onStyleChange: (AppStyle) -> Unit,
    login: LoginViewModel,
    accounts: AccountsViewModel,
    mappings: MappingsViewModel,
    folders: DriveFolderTreeCache,
    icon: Painter? = null,
    themeSaveFailed: Boolean = false,
    onRetryThemeSave: () -> Unit = {},
    sync: ManualSync? = null,
) {
    // A leitura local decide a primeira tela: apresentação sem contas, Dashboard com contas salvas.
    // collectAsState converte StateFlow em estado observável; não copia tokens para a composição.
    val loginState by login.state.collectAsState()
    val accountsState by accounts.state.collectAsState()
    var destination by remember { mutableStateOf(AppDestination.ACCOUNTS) }
    var mappingAccountId by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(login) { login.start() }
    LaunchedEffect(loginState.navigation) {
        loginState.navigation?.let { navigation ->
            destination = navigation.destination
            mappingAccountId = navigation.accountId
            login.consumeNavigation(navigation)
        }
    }

    // O contexto escolhido explicitamente prevalece; ao iniciar ou remover essa conta,
    // usamos a preferência visual, com primeira conta como fallback determinístico.
    LaunchedEffect(loginState.accounts) {
        val ids = loginState.accounts.map { it.account.id }.toSet()
        folders.retainAccounts(ids)
        sync?.retainAccounts(ids)
        if (loginState.accounts.none { it.account.id == mappingAccountId }) {
            mappingAccountId = (loginState.accounts.find { it.account.isDefault }
                ?: loginState.accounts.firstOrNull())?.account?.id
        }
    }

    GoDriveSyncTheme(style) {
        val palette = LocalAppPalette.current
        // Surface fornece cor do texto aos descendentes. O fundo transparente permite
        // ver o gradiente desenhado abaixo; a janela do sistema continua opaca.
        Surface(color = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground) {
            Column(
                modifier = Modifier.fillMaxSize().drawWithCache {
                    // drawWithCache reutiliza o pincel enquanto seus dados/tamanho forem válidos.
                    // O gradiente é desenhado atrás dos filhos; não há animação contínua.
                    val background = Brush.linearGradient(
                        colors = listOf(palette.backgroundStart, palette.backgroundEnd),
                        start = Offset.Zero, end = Offset(size.width * .85f, size.height),
                    )
                    onDrawBehind { drawRect(background) }
                }.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (icon != null) Image(icon, contentDescription = null, modifier = Modifier.size(52.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Go Drive Sync", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text("Seu mundo, em sincronia.", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { destination = AppDestination.SETTINGS }) {
                        Icon(AppIcons.Settings, contentDescription = null, modifier = Modifier.size(17.dp))
                        Text("Tema: ${style.label}", modifier = Modifier.padding(start = 8.dp))
                    }
                }
                // weight ocupa a altura restante entre cabeçalho e rodapé. Row organiza
                // os filhos lado a lado; a sidebar mantém largura fixa e o conteúdo expande.
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Sidebar(destination, { destination = it })
                    AppPanel(Modifier.weight(1f).fillMaxSize(), padding = PaddingValues(20.dp)) {
                        Text(destination.label, style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                        Text(destination.subtitle, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        // Uma nova chave recria este trecho ao trocar de tela. Por isso a
                        // rolagem começa no topo; trocar apenas o tema preserva a posição.
                        key(destination) {
                            val scrollState = rememberScrollState()
                            // Box permite sobrepor a barra ao conteúdo. Ambos usam o mesmo
                            // scrollState, semelhante ao modelo de rolagem de um JScrollPane.
                            Box(Modifier.weight(1f)) {
                                Column(Modifier.fillMaxSize().verticalScroll(scrollState).padding(end = 12.dp, bottom = 4.dp)) {
                                    if (destination == AppDestination.ACCOUNTS) {
                                        AccountsScreen(loginState, accountsState, { login.authorize() }, login::authorize,
                                            login::refresh, login::reload, login::cancelAuthorization, login::viewMappings,
                                            accounts::setDefault, accounts::requestRemoval, accounts::confirmRemoval,
                                            accounts::cancelRemoval)
                                    } else if (destination == AppDestination.MAPPINGS) {
                                        val account = loginState.accounts.find { it.account.id == mappingAccountId }?.account
                                        if (account == null) {
                                            Text("Escolha uma conta para ver seus mapeamentos.")
                                            TextButton({ destination = AppDestination.ACCOUNTS }) { Text("Ver contas") }
                                        } else key(account.id) {
                                            // A chave descarta rascunhos ao trocar de conta. O efeito consulta o banco
                                            // na entrada da tela; a guarda evita desenhar resultados do contexto anterior.
                                            DisposableEffect(account.id, mappings) {
                                                mappings.open(account.id)
                                                onDispose { mappings.leave() }
                                            }
                                            Text("Mapeamentos de ${account.email}", style = MaterialTheme.typography.titleMedium,
                                                modifier = Modifier.padding(bottom = 12.dp))
                                            val state = mappings.state.takeIf { it.accountId == account.id } ?: MappingsState()
                                            MappingsScreen(state, remember(account.id) { folders.forAccount(account) },
                                                { mappings.open(account.id) }, mappings::show,
                                                mappings::save, mappings::confirmRemoval,
                                                onSync = sync?.let { manual ->
                                                    { owner, id -> if (account.id == owner) manual.start(account, id) }
                                                }, syncBusy = sync?.busy == true, syncMappingId = sync?.mappingId)
                                        }
                                    } else if (destination == AppDestination.SYNC && sync != null &&
                                        sync.progress.phase != SyncPhase.IDLE) {
                                        // O rodapé mantém a ação de cancelar. Aqui há espaço para o último caminho
                                        // completo e o motivo da falha, inclusive com nomes compridos.
                                        val current = sync.progress
                                        Text("Operações concluídas · ${current.completed} de ${current.total}",
                                            style = MaterialTheme.typography.titleMedium)
                                        current.last?.let { last ->
                                            Text(last.operation.path.toString())
                                            last.exportMimeType?.let { Text("Formato · $it") }
                                            last.message?.let { Text(it) }
                                        }
                                        TextButton({ destination = AppDestination.MAPPINGS }) { Text("Ver mapeamentos") }
                                    } else {
                                        DestinationScreen(destination, style, onStyleChange, themeSaveFailed,
                                            onRetryThemeSave, loginState.accounts.size) {
                                            destination = it
                                        }
                                    }
                                }
                                if (scrollState.maxValue > 0) {
                                    VerticalScrollbar(
                                        adapter = rememberScrollbarAdapter(scrollState),
                                        modifier = Modifier.align(Alignment.CenterEnd),
                                        style = LocalScrollbarStyle.current.copy(
                                            thickness = 4.dp,
                                            unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .25f),
                                            hoverColor = MaterialTheme.colorScheme.primary.copy(alpha = .7f),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
                // O estado do motor sobrevive à navegação e pode ser cancelado de qualquer tela.
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SyncStatus(sync?.progress ?: SyncProgress(), { sync?.cancel() }, Modifier.weight(1f))
                    Text("${loginState.accounts.size} conta(s) salva(s)", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
