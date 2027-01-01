package com.godrivesync.ui.components.local

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.godrivesync.ui.components.AppIcons
import java.io.File
import java.lang.reflect.InvocationTargetException
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

/**
 * Contrato do seletor de pasta local. Como uma interface funcional de Java, pode ser
 * implementado por uma lambda nos testes sem abrir janela do sistema operacional.
 */
fun interface LocalFolderChooser {
    /**
     * Abre o diálogo de escolha e devolve o caminho absoluto da pasta confirmada.
     * Deve retornar null quando o usuário cancelar. [initialPath] é apenas uma sugestão
     * de diretório inicial e pode estar vazio ou inválido.
     */
    fun choose(initialPath: String?): String?
}

/**
 * Seletor padrão baseado em [JFileChooser], disponível no Swing do JDK sem dependências extras.
 * O modo DIRECTORIES_ONLY mostra somente pastas; o botão nativo "Nova pasta" cobre a
 * criação de um diretório novo quando o sistema operacional oferece o recurso.
 */
object NativeLocalFolderChooser : LocalFolderChooser {
    /**
     * Abre o diálogo modal e aguarda a escolha. Como no Swing, o componente deve ser
     * usado na thread de eventos; se o chamador estiver em outra thread, o trabalho é
     * transferido para a EDT com invokeAndWait. A execução bloqueia o chamador durante
     * o diálogo, do mesmo modo que showOpenDialog em um botão de um JFrame.
     */
    override fun choose(initialPath: String?): String? {
        var selected: File? = null
        // A variável local é escrita e lida pela mesma chamada síncrona, sem estado compartilhado.
        val openDialog = Runnable {
            val chooser = JFileChooser(initialDirectory(initialPath))
            chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            chooser.dialogTitle = "Escolha a pasta local"
            chooser.isAcceptAllFileFilterUsed = false
            if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                selected = chooser.selectedFile
            }
        }
        try {
            if (SwingUtilities.isEventDispatchThread()) openDialog.run()
            else SwingUtilities.invokeAndWait(openDialog)
        } catch (_: InterruptedException) {
            // Preserva a sinalização de interrupção, como exige o contrato de threads do Java.
            Thread.currentThread().interrupt()
            return null
        } catch (_: InvocationTargetException) {
            // Uma falha ao montar o diálogo nativo equivale a não escolher pasta.
            return null
        }
        return selected?.let(::absoluteFolderPath)
    }
}

/**
 * Normaliza o diretório devolvido pelo diálogo para um caminho absoluto canônico em texto.
 * Não exige que o caminho ainda exista, pois a gravação no banco acontece depois.
 */
internal fun absoluteFolderPath(directory: File): String =
    directory.toPath().toAbsolutePath().normalize().toString()

/**
 * Converte o texto do formulário em diretório inicial apenas quando ele já aponta para
 * uma pasta existente. Caminho vazio, inexistente ou que aponta para arquivo cai no
 * diretório padrão do diálogo nativo.
 */
internal fun initialDirectory(initialPath: String?): File? {
    val text = initialPath?.trim().orEmpty()
    if (text.isEmpty()) return null
    return File(text).takeIf { it.isDirectory }?.absoluteFile
}

/**
 * Componente reutilizável do formulário para escolher uma pasta no computador.
 * O campo permite digitação manual e o botão abaixo abre o diálogo nativo.
 * O estado é elevado: [path] vem do pai e [onPathChange] publica cada alteração;
 * assim fechar e reabrir o formulário pelo estado do diálogo descarta o rascunho.
 * [enabled] desabilita campo e botão durante uma gravação; [chooser] permite trocar
 * a implementação em testes. Uma composição é reexecutada quando [path] muda, sem
 * guardar cópia local do texto nem efeitos de rede.
 */
@Composable
fun LocalFolderPicker(
    path: String,
    onPathChange: (String) -> Unit,
    enabled: Boolean,
    chooser: LocalFolderChooser = NativeLocalFolderChooser,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            value = path,
            onValueChange = onPathChange,
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            singleLine = true,
            label = { Text("Caminho absoluto da pasta local") },
        )
        OutlinedButton(
            onClick = {
                // O callback do botão roda na thread da interface; o diálogo modal mantém
                // o formulário congelado até o usuário confirmar ou cancelar. Cancelar
                // devolve null e mantém intocado o texto que já estava no campo.
                chooser.choose(path)?.let(onPathChange)
            },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(AppIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
            Text("Escolher pasta local", modifier = Modifier.padding(start = 8.dp))
        }
    }
}
