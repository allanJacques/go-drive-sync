package com.godrivesync.ui.screens.sync

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.godrivesync.drive.sync.SyncPhase
import com.godrivesync.drive.sync.SyncProgress

/**
 * Desenha uma fotografia da rodada. O indicador começa indeterminado durante a comparação.
 * Depois, cada conclusão atualiza a fração. O callback de cancelamento pertence à janela.
 */
@Composable
internal fun SyncStatus(progress: SyncProgress, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val active = progress.phase == SyncPhase.COMPARING || progress.phase == SyncPhase.RUNNING
    val description = when (progress.phase) {
        SyncPhase.IDLE -> "Nenhuma sincronização em andamento"
        SyncPhase.COMPARING -> "Comparando arquivos…"
        SyncPhase.RUNNING -> "Sincronizando · ${progress.completed} de ${progress.total} · ${(progress.fraction * 100).toInt()}%"
        SyncPhase.FAILED -> "Falha na sincronização. Verifique a conexão e as pastas."
        SyncPhase.CANCELLED -> "Sincronização cancelada · ${progress.completed} de ${progress.total}"
        SyncPhase.COMPLETED -> when {
            progress.total == 0 -> "Nenhuma operação pendente"
            progress.failed + progress.skipped > 0 ->
                "Sincronização encerrada · Falhas ${progress.failed} · Ignorados ${progress.skipped}"
            else -> "Sincronização concluída · ${progress.completed} de ${progress.total}"
        }
    }
    // weight reserva o espaço do botão. Nomes longos cedem espaço ao contador e à ação.
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(description, style = MaterialTheme.typography.bodySmall,
                    color = if (progress.phase == SyncPhase.FAILED || progress.failed > 0) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant)
                if (active) progress.last?.let {
                    Text(it.operation.path.toString(), style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (progress.phase == SyncPhase.COMPARING) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (progress.phase == SyncPhase.RUNNING) {
                LinearProgressIndicator(progress = { progress.fraction }, modifier = Modifier.fillMaxWidth())
            }
        }
        if (active) TextButton(onCancel) { Text("Cancelar") }
    }
}
