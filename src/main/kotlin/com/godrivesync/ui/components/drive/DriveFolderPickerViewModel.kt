package com.godrivesync.ui.components.drive

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.godrivesync.data.models.SavedAccount
import com.godrivesync.drive.api.DriveFileSummary
import com.godrivesync.drive.auth.CredentialException
import com.godrivesync.drive.auth.CredentialFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.Collator
import java.util.Locale

/** Pasta identificada pelo ID. O pai é nulo na raiz ou quando só temos o vínculo salvo no H2. */
data class DriveFolderNode(val id: String, val name: String, val parentId: String?)

/** Alias estável aceito pelo Drive em todas as contas. */
val myDrive = DriveFolderNode("root", "Meu Drive", null)

/**
 * Mantém uma árvore por conta enquanto a janela estiver aberta. A fábrica só cria o modelo
 * quando a tela precisa dele. A primeira chamada de rede depende da abertura do seletor.
 */
class DriveFolderTreeCache(private val create: (SavedAccount) -> DriveFolderPickerViewModel) {
    /** Acesso restrito à thread gráfica. A chave é o ID local, nunca o e-mail ou o token. */
    private val models = mutableMapOf<Int, DriveFolderPickerViewModel>()

    /** Reutiliza dados e expansões ao voltar para a mesma conta. */
    fun forAccount(account: SavedAccount) = models.getOrPut(account.id) { create(account) }

    /** Descarta nomes, IDs e consultas das contas que saíram do aplicativo. */
    fun retainAccounts(ids: Set<Int>) {
        for (id in models.keys - ids) models.remove(id)?.close()
    }
}

/**
 * Índice imutável da árvore. Chave ausente em [children] significa "ainda desconhecido".
 * Lista vazia significa que a consulta confirmou uma folha, portanto sem seta.
 */
internal data class FolderIndex(
    val nodes: Map<String, DriveFolderNode> = mapOf(myDrive.id to myDrive),
    val children: Map<String, List<DriveFolderNode>> = emptyMap(),
    val complete: Boolean = false,
) {
    /** Reconstrói o caminho por ID, da raiz até a seleção, sem depender do texto apresentado. */
    fun path(id: String?): List<DriveFolderNode> =
        generateSequence(nodes[id]) { nodes[it.parentId] }.toList().asReversed()

    /**
     * Acrescenta os filhos de [parents] ou refaz o índice completo se os pais forem null.
     * O Drive devolve o ID real da raiz em parents. A consulta inicial por "root" fornece
     * os pontos de entrada, excluindo do percurso os compartilhamentos soltos da conta.
     */
    fun include(parents: List<String>?, files: List<DriveFileSummary>): FolderIndex {
        val all = parents == null
        val firstLevel = children[myDrive.id].orEmpty()
        val byParent = files.groupBy { it.parents.firstOrNull() }
        val result = if (all) mutableMapOf(myDrive.id to myDrive) else nodes.toMutableMap()
        val groups = if (all) mutableMapOf() else children.toMutableMap()
        val queue = ArrayDeque(parents ?: listOf(myDrive.id))
        val order = Collator.getInstance(Locale.forLanguageTag("pt-BR"))
        // Percurso iterativo evita recursão profunda. Um ID já visitado não pode criar um ciclo.
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            val items = when {
                parent == myDrive.id && all -> firstLevel
                else -> (if (parent == myDrive.id) files else byParent[parent].orEmpty())
                    .map { DriveFolderNode(it.id, it.name, parent) }
            }
            groups[parent] = items.filter { node ->
                val fresh = result.putIfAbsent(node.id, node) == null
                if (fresh && all) queue.addLast(node.id)
                fresh
            }.sortedWith(compareBy<DriveFolderNode, String>(order) { it.name }.thenBy { it.id })
        }
        return FolderIndex(result, groups, all || groups[myDrive.id]?.isEmpty() == true)
    }
}

/**
 * Coordena a navegação de uma conta na thread gráfica de [scope]. [list] busca filhos em
 * lote ou o catálogo completo com null. [worker] tira a montagem e a ordenação da UI.
 * A seleção é provisória até o formulário receber a confirmação do usuário.
 */
class DriveFolderPickerViewModel(
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher = Dispatchers.Default,
    private val list: suspend (List<String>?) -> List<DriveFileSummary>,
) {
    /** Cada troca do índice avisa o Compose para recalcular apenas as linhas visíveis. */
    internal var index by mutableStateOf(FolderIndex())
        private set
    /** Recolher um pai conserva as expansões dos descendentes. */
    internal var expanded by mutableStateOf(setOf(myDrive.id))
        private set
    /** ID do rascunho atual, inclusive durante a busca de uma pasta em edição. */
    internal var selectedId by mutableStateOf<String?>(null)
        private set
    /** Mensagem local, sem nomes, identificadores ou respostas brutas do serviço. */
    internal var error by mutableStateOf<String?>(null)
        private set
    /** Todas as consultas de uma abertura são filhas deste trabalho cancelável. */
    private var session: CoroutineScope? = null
    /** Impede repetir consultas ao recolher e reabrir rapidamente o mesmo ramo. */
    private val pending = mutableSetOf<String>()
    /** Ordena a aplicação dos resultados concorrentes sem bloquear a thread gráfica nem a rede. */
    private val updates = Mutex()

    /** Inicia o rascunho com o valor confirmado e reaproveita uma árvore completa. */
    fun open(current: String?) {
        selectedId = current
        if (index.complete) revealSelection() else refresh()
    }

    /** Interrompe as consultas da sessão. A seleção confirmada continua sob controle do formulário. */
    fun close() {
        session?.cancel()
        session = null
        pending.clear()
        selectedId = null
    }

    /** Publica primeiro a raiz, depois as setas do primeiro nível e por fim o catálogo completo. */
    fun refresh() {
        session?.cancel()
        pending.clear()
        error = null
        index = FolderIndex()
        session = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
        request(listOf(myDrive.id)) {
            val roots = index.children.getValue(myDrive.id)
            if (roots.isNotEmpty()) request(roots.map { it.id }) {
                if (roots.all { index.children.getValue(it.id).isEmpty() }) {
                    // Todas as pastas da raiz são folhas. Não há níveis adicionais para buscar.
                    index = index.copy(complete = true)
                } else request(null)
            }
        }
    }

    /** Atualiza a escolha provisória pelo ID, sem alterar as expansões nem gravar no banco. */
    fun select(id: String) {
        if (id in index.nodes) selectedId = id
    }

    /** Expandir seleciona a pasta e antecipa as setas dos filhos. Recolher conserva a escolha atual. */
    fun toggle(id: String) {
        val children = index.children[id]?.takeIf { it.isNotEmpty() } ?: return
        if (id in expanded) {
            expanded = expanded - id
        } else {
            select(id)
            expanded = expanded + id
            val missing = children.map { it.id }.filter { it !in index.children && it !in pending }
            if (missing.isNotEmpty()) request(missing)
        }
    }

    /** Torna visível a pasta já salva quando a árvore a encontra durante a edição. */
    private fun revealSelection() {
        expanded = expanded + index.path(selectedId).dropLast(1).map { it.id }
    }

    /** Executa uma etapa ou antecipação. O catálogo completo prevalece sobre lotes atrasados. */
    private fun request(parents: List<String>?, then: () -> Unit = {}) {
        val active = session ?: return
        if (parents != null) pending.addAll(parents)
        active.launch {
            try {
                val files = list(parents)
                ensureActive()
                updates.withLock {
                    if (index.complete) return@launch
                    // A montagem usa a última fotografia publicada. Ao voltar à thread
                    // gráfica, o cancelamento impede publicar dados de uma sessão anterior.
                    val snapshot = index
                    val next = withContext(worker) { snapshot.include(parents, files) }
                    ensureActive()
                    index = next
                    if (selectedId !in snapshot.nodes && selectedId in next.nodes) revealSelection()
                    if (index.complete) error = null
                }
                then()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                if (!index.complete) error = if (failure is CredentialException &&
                    failure.reason == CredentialFailure.REAUTHORIZATION_REQUIRED) {
                    "Reconecte esta conta na tela Contas."
                } else "Não foi possível carregar todas as pastas."
            } finally {
                if (session === active && parents != null) pending.removeAll(parents.toSet())
            }
        }
    }
}
