package com.godrivesync.drive.sync

import com.godrivesync.data.db.repositories.MappingRepository
import com.godrivesync.data.db.repositories.SyncStateRepository
import com.godrivesync.data.models.FolderMapping
import com.godrivesync.data.models.LocalVersion
import com.godrivesync.drive.api.DriveApiClient
import com.godrivesync.drive.api.DriveExportCatalog
import com.godrivesync.drive.api.DriveFileSummary
import com.godrivesync.drive.api.GoogleDocumentType
import com.godrivesync.drive.auth.CredentialException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant

/**
 * Compara e sincroniza as pastas habilitadas de uma conta. O construtor interno permite simular as duas
 * leituras do Drive nos testes, mantendo os mesmos repositórios e a varredura real do disco.
 */
class SyncEngine internal constructor(
    private val accountId: Int,
    private val mappings: MappingRepository,
    private val state: SyncStateRepository,
    private val listFiles: suspend (String) -> List<DriveFileSummary>,
    private val listFormats: suspend () -> DriveExportCatalog,
    private val client: DriveApiClient? = null,
    concurrency: SyncConcurrency = SyncConcurrency.default,
) {
    /** Usa o cliente autenticado da conta. A construção não acessa o banco nem faz consultas remotas. */
    constructor(
        client: DriveApiClient, mappings: MappingRepository, state: SyncStateRepository,
        concurrency: SyncConcurrency = SyncConcurrency.default,
    ) : this(client.accountId, mappings, state, client::listFiles, client::listExportFormats, client, concurrency)

    /** A fila pertence ao motor. Somente ela altera os fluxos expostos em modo de leitura. */
    private val queue = SyncQueue(concurrency)
    val progress = queue.progress.asStateFlow()
    val events = queue.events.asSharedFlow()

    /**
     * Executa uma rodada explícita da conta ou só do [mappingId] solicitado. [selectedFormats] fornece
     * a preferência atual tanto no planejamento quanto antes de publicar ou remover uma saída.
     * Cancelar o chamador cancela os consumidores. O próximo ciclo reconcilia efeitos já iniciados.
     */
    suspend fun synchronize(
        mappingId: Int? = null,
        selectedFormats: () -> Map<GoogleDocumentType, Set<String>> = { emptyMap() },
    ): SyncProgress {
        val executor = SyncExecutor(checkNotNull(client), state, selectedFormats)
        return queue.run(accountId, executor) {
            val active = mappings.findByAccountId(accountId).filter { it.enabled && (mappingId == null || it.id == mappingId) }
            if (mappingId != null) check(active.size == 1) { "Mapeamento ausente ou pausado." }
            val pending = active.associateWith { executor.recover(it) }
            plan(active, selectedFormats()).map { plan ->
                val blocked = pending.getValue(plan.mapping)
                if (blocked.isEmpty()) plan else {
                    // Uma pasta incerta protege seus descendentes. Outra saída do mesmo original
                    // ainda pode concluir, pois cada formato tem destino próprio.
                    val safe = plan.operations.filterNot { op ->
                        blocked.any { failure ->
                            op.path.startsWith(failure.path) ||
                                (op.remote?.id == failure.driveFileId && op.outputMime == failure.mimeType)
                        }
                    }
                    plan.copy(operations = blocked + safe)
                }
            }
        }
    }

    /**
     * Produz planos sem executar transferências ou confirmar estado. [selectedFormats] representa a
     * preferência por tipo, distinta do catálogo disponível. Uma falha de varredura ou cancelamento
     * interrompe a comparação para nunca interpretar resultados parciais como exclusões.
     */
    suspend fun compare(selectedFormats: Map<GoogleDocumentType, Set<String>> = emptyMap()): List<SyncPlan> =
        withContext(Dispatchers.IO) {
            plan(mappings.findByAccountId(accountId).filter { it.enabled }, selectedFormats)
        }

    /** Compartilha uma consulta ao catálogo entre todas as pastas incluídas na mesma rodada. */
    private suspend fun plan(
        active: List<FolderMapping>, selectedFormats: Map<GoogleDocumentType, Set<String>>,
    ): List<SyncPlan> {
        // O catálogo só é necessário quando uma exportação está pendente. Compartilhá-lo nesta
        // rodada evita consultar a conta para cada formato e permite nova consulta na próxima.
        var catalog: Result<DriveExportCatalog>? = null
        val formats = selectedFormats.mapValues { it.value.toSet() }
        if (active.isEmpty()) return emptyList()
        // Duas raízes podem coincidir ou uma conter a outra. Além das cópias já gravadas,
        // os destinos dos planos anteriores ficam reservados até o fim desta comparação.
        val protectedPaths = state.overlappingExports(active).toMutableSet()
        return active.map { mapping ->
            currentCoroutineContext().ensureActive()
            val bindings = state.bindings(mapping)
            val root = Path.of(mapping.localFolderPath).normalize()
            val local = scanLocal(root)
            val drive = scanDrive(mapping)
            val policy = SyncDirectionPolicy(mapping.syncDirection, formats)
            val planner = SyncPlanner(mapping, local, drive, bindings, policy, protectedPaths)
            val operations = planner.compare {
                // Uma indisponibilidade da consulta afeta somente as conversões. Guardar também
                // essa falha evita repetir a consulta para cada documento da mesma conta.
                val result = catalog ?: try {
                    Result.success(listFormats())
                } catch (failure: CredentialException) {
                    Result.failure(failure)
                }
                catalog = result
                result.getOrThrow().also {
                    require(it.accountId == accountId) { "O catálogo pertence a outra conta." }
                }
            }
            for (operation in operations) {
                if (operation is SyncOperation.Export || operation is SyncOperation.Download) {
                    protectedPaths.add(root.resolve(operation.path))
                }
            }
            SyncPlan(mapping, operations)
        }
    }

    /**
     * Percorre os filhos imediatos de cada pasta sem recursão na pilha da JVM. Um ID repetido
     * indica ciclo ou listagem instável. Pastas homônimas não podem compartilhar a mesma raiz local.
     */
    private suspend fun scanDrive(mapping: FolderMapping): DriveTree {
        val folders = mutableMapOf(Path.of("") to mapping.driveFolderId)
        val files = mutableMapOf<Path, MutableList<DriveFileSummary>>()
        val visited = mutableSetOf(mapping.driveFolderId)
        val pending = ArrayDeque(folders.keys)
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            for (item in listFiles(folders.getValue(parent))) {
                currentCoroutineContext().ensureActive()
                check(visited.add(item.id)) { "O Drive repetiu um ID durante a varredura." }
                val path = parent.resolve(safeName(item.name))
                check(path !in folders && (!item.isFolder || path !in files)) {
                    "Há uma pasta com nome ambíguo no Drive."
                }
                if (item.isFolder) {
                    folders[path] = item.id
                    pending.addLast(path)
                } else {
                    files.getOrPut(path) { mutableListOf() }.add(item)
                }
            }
        }
        return DriveTree(folders, files)
    }

    /** Um nome remoto precisa representar exatamente um componente, em qualquer sistema suportado. */
    private fun safeName(name: String): Path {
        require(name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\\' !in name) {
            "Nome remoto inválido para o sistema de arquivos."
        }
        return Path.of(name).also { require(it.root == null && it.nameCount == 1) }
    }

    /**
     * Lê os metadados fora da thread gráfica. File.walk normalmente tolera falhas em subpastas,
     * por isso onFail propaga a exceção. A raiz ausente ou um link simbólico também impede
     * concluir que um arquivo desapareceu. Nenhum destino pode atravessar um link para fora da raiz.
     */
    private suspend fun scanLocal(root: Path): LocalTree {
        require(root.isAbsolute) { "O caminho do mapeamento deve ser absoluto." }
        val base = root.normalize()
        if (!Files.isDirectory(base, NOFOLLOW_LINKS)) throw IOException("Pasta local indisponível.")
        val files = mutableMapOf<Path, LocalVersion>()
        val folders = mutableSetOf<Path>()
        val walk = base.toFile().walk().onFail { _, cause -> throw cause }
        for (entry in walk) {
            currentCoroutineContext().ensureActive()
            val attributes = Files.readAttributes(entry.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            val path = base.relativize(entry.toPath())
            when {
                attributes.isDirectory -> folders.add(path)
                attributes.isRegularFile -> files[path] = LocalVersion(
                    attributes.size(), Instant.ofEpochMilli(attributes.lastModifiedTime().toMillis()),
                )
                else -> throw IOException("A pasta contém um link simbólico ou arquivo especial.")
            }
        }
        if (Path.of("") !in folders) throw IOException("Pasta local indisponível durante a varredura.")
        return LocalTree(folders, files)
    }
}

/** Inventário local completo. Diretórios também reservam nomes no planejamento das exportações. */
internal class LocalTree(val folders: Set<Path>, val files: Map<Path, LocalVersion>)

/** Arquivos agrupados pelo caminho para preservar homônimos. A chave vazia representa a raiz mapeada. */
internal class DriveTree(val folders: Map<Path, String>, val files: Map<Path, List<DriveFileSummary>>)
