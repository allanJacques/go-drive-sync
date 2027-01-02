# Go Drive Sync — Plano do Projeto

> **Status:** Rascunho / Planejamento
> **Última atualização:** 2027-01-02
> **Aviso:** Este documento é um rascunho. Decisões podem ser revistas durante a implementação.

---

## 1. Visão Geral

**Go Drive Sync** é um cliente desktop para Google Drive que sincroniza pastas da nuvem com pastas locais. O aplicativo suporta múltiplas contas Google, mapeamento flexível de pastas (nuvem ↔ local), sincronização bidirecional ou download-only, e mantém um histórico completo de operações.

### Funcionalidades Principais

- **Multi-conta:** Login com uma ou mais contas Google simultaneamente
- **Mapeamento de pastas:** Configurar quais pastas da nuvem correspondem a quais pastas no computador
- **Sincronização bidirecional (↔):** Arquivos binários (PDF, imagens, ZIP, etc.) podem ser baixados e enviados
- **Download-only (↓):** Arquivos nativos Google (Docs, Sheets, Slides) são apenas baixados (convertidos via `files.export`)
- **Sincronização incremental:** Polling via `changes.list` para detectar mudanças sem varrer tudo
- **Histórico:** Registro de todos os downloads e uploads com status, tamanho e timestamp
- **Barra de progresso em tempo real:** Status da sincronização sempre visível

---

## 2. Stack Tecnológica — Versões

| Componente | Versão |
|---|---|
| JDK | Java 25 LTS |
| Kotlin JVM / Compose Compiler / Serialization Plugin | 2.4.21 |
| Compose Multiplatform Desktop | 1.12.2 |
| Material 3 | 1.9.0 (estável) |
| Gradle Wrapper | 9.7.0 |
| Foojay Resolver | 1.0.0 |
| Exposed (core + JDBC + Java Time) | 1.6.0 |
| H2 | 2.4.240 |
| Flyway (migrações SQL) | 13.12.1 |
| Koin (DSL) | 4.2.2 |
| kotlinx-coroutines (core + Swing) | 1.11.0 |
| kotlinx-serialization-json | 1.11.0 |
| Google API Client | 2.9.2 |
| Google OAuth Client / Jetty | 1.39.0 |
| Google Drive SDK | v3-rev20260901-2.0.0 |

JDK 25 para Gradle, compilação e execução. As versões declaradas estão no `build.gradle.kts`.

---

## 3. Tabelas do Banco de Dados (Exposed + H2)

O esquema é criado e atualizado pelo Flyway antes de abrir a janela. As definições
Exposed continuam descrevendo as colunas para consultas e gravações. Scripts ficam
em `src/main/resources/db/migration`, começando por `V1__cria_tabelas_iniciais.sql`.
Alterações futuras exigem uma nova migração e atualização das Table correspondentes;
não editar scripts já aplicados. Bancos anteriores ao Flyway são adotados como V1
somente após conferir a estrutura conhecida. Detalhes em [Banco de dados](docs/BANCO-DE-DADOS.md).

### 3.1 `accounts`

| Coluna | Tipo | Descrição |
|---|---|---|
| `id` | INT (PK, AUTO_INCREMENT) | Identificador único |
| `email` | VARCHAR(255) UNIQUE NOT NULL | Email da conta Google |
| `access_token` | TEXT NOT NULL | Token OAuth 2.0 (criptografado) |
| `refresh_token` | TEXT NOT NULL | Refresh token para renovação |
| `token_expiry` | DATETIME NOT NULL | Expiração do access_token |
| `is_default` | BOOLEAN DEFAULT FALSE | Conta padrão ao abrir o app |
| `last_full_sync` | DATETIME NULLABLE | Última sincronização completa |
| `changes_page_token` | TEXT NULLABLE | Posição confirmada na leitura incremental do Drive (V2) |
| `created_at` | DATETIME DEFAULT NOW | Data de criação do registro |

### 3.2 `folder_mappings`

| Coluna | Tipo | Descrição |
|---|---|---|
| `id` | INT (PK, AUTO_INCREMENT) | Identificador único |
| `account_id` | INT FK → accounts.id | Conta proprietária |
| `drive_folder_id` | VARCHAR(100) NOT NULL | ID da pasta no Google Drive |
| `drive_folder_name` | VARCHAR(255) | Nome visível da pasta na nuvem |
| `local_folder_path` | TEXT NOT NULL | Caminho absoluto no computador |
| `sync_direction` | VARCHAR(20) DEFAULT 'BIDIRECTIONAL' | `BIDIRECTIONAL` ou `DOWNLOAD_ONLY` |
| `last_sync` | DATETIME NULLABLE | Última sincronização deste mapeamento |
| `enabled` | BOOLEAN DEFAULT TRUE | Pausar/ativar mapeamento |

### 3.3 `sync_history`

| Coluna | Tipo | Descrição |
|---|---|---|
| `id` | INT (PK, AUTO_INCREMENT) | Identificador único |
| `account_id` | INT FK → accounts.id | Conta da operação |
| `mapping_id` | INT FK → folder_mappings.id NULLABLE | Mapeamento relacionado |
| `drive_file_id` | VARCHAR(100) | ID do arquivo no Drive |
| `file_name` | VARCHAR(255) | Nome do arquivo |
| `file_path` | TEXT | Caminho local do arquivo |
| `direction` | VARCHAR(10) NOT NULL | `DOWNLOAD` ou `UPLOAD` |
| `status` | VARCHAR(10) NOT NULL | `SUCCESS`, `FAILED`, `SKIPPED` |
| `file_size` | BIGINT | Tamanho em bytes |
| `timestamp` | DATETIME DEFAULT NOW | Momento da operação |
| `error_message` | TEXT NULLABLE | Motivo da falha (se houver) |

---

### 3.4 Estado confirmado por mapeamento (V3)

`synced_files` vincula um binário ao mapeamento e ao ID do Drive. `exported_files`
distingue ainda o MIME de cada saída. Ambas registram o caminho relativo, o tamanho
local e os instantes local e remoto confirmados. O mapeamento determina a conta.
A limpeza do histórico preserva esses dados. [Contrato de persistência](docs/BANCO-DE-DADOS.md#estado-confirmado-dos-arquivos)

### 3.5 Operações pendentes (V4)

`pending_sync` guarda a identidade e a versão de cada operação recuperável por
mapeamento e caminho. Uma criação reservada mantém o mesmo ID se o Drive aceitar
o envio e a resposta se perder. [Recuperação da fila](docs/BANCO-DE-DADOS.md#recuperação-de-operações-pendentes)

## 4. Layout e Telas

### Navegação

```
┌──────────────┬──────────────────────────────────────┐
│              │                                      │
│  Sidebar     │  Conteúdo da tela selecionada        │
│              │                                      │
│  📊 Dashboard│                                      │
│  🔄 Sincr.   │                                      │
│  📋 Histórico│                                      │
│  ⚙️ Mapeam.  │                                      │
│  👥 Contas   │                                      │
│  ⚙️ Config.  │                                      │
│              │                                      │
├──────────────┴──────────────────────────────────────┤
│  Barra inferior fixa: status da sincronização       │
└─────────────────────────────────────────────────────┘
```

### 4.1 Conexão de contas e restauração automática

**Propósito:** Adicionar contas e recuperar automaticamente todas as conexões salvas.
Não existe uma conta ativa exclusiva: o contexto visual de uma conta não limita o motor de sincronização.

```
┌──────────────────────────────────────────┐
│  🔵 allan@gmail.com                      │
│     Acesso confirmado [Ver mapeamentos] │
│  🔵 trabalho@empresa.com                 │
│     Reconexão necessária [Reconectar]   │
│                                          │
│  [+ Adicionar conta Google]              │
└──────────────────────────────────────────┘
```

- Primeiro uso: apenas o botão "+ Adicionar conta Google"
- Multi-conta: cartões com avatar/e-mail e status independente. Sem botão "Entrar" obrigatório.
- Reabertura: restaura todas as contas locais e abre Dashboard antes de aguardar rede.
- "Adicionar conta Google" autoriza e salva; "Reconectar" recupera uma autorização inválida por ação explícita.
- "Ver mapeamentos" escolhe apenas o contexto visual, sem desativar as outras contas.
- Agendamento futuro (#24): retomar automaticamente os mapeamentos habilitados de todas as contas,
  com concorrência limitada e falhas isoladas. Conta padrão é preferência visual, não exclusividade.
- Fluxo OAuth: servidor loopback (preferencialmente 127.0.0.1, porta disponível) → abre navegador → captura código → troca por tokens → salva no banco

### 4.2 Tela de Mapeamento de Pastas

**Propósito:** Configurar quais pastas da nuvem correspondem a quais pastas locais.

```
┌──────────────────────────────────────────┐
│  Mapeamentos — allan@gmail.com            │
│                                          │
│  ☁️ Meu Drive/Nuvem → ~/nuvem            │
│     ↕ Bidirecional    [✕] [Sincronizar]  │
│                                          │
│  ☁️ Meu Drive/Fotos → ~/fotos            │
│     ↓ Somente download [✕] [Sincronizar] │
│                                          │
│  [+ Novo mapeamento]                     │
└──────────────────────────────────────────┘
```

- Cada mapeamento mostra: nome da pasta na nuvem → caminho local
- Ícone de direção: ↕ (bidirecional) ou ↓ (download-only)
- Botões: remover (✕), sincronizar agora
- Modal de criação: seletor de pasta na nuvem (navegar estrutura do Drive) + seletor de pasta local (diálogo nativo do SO) + escolha de direção

A #18 entrega o cadastro dos vínculos por conta. Na #19, o seletor em árvore substitui
a digitação de ID e nome no cadastro e na edição. A raiz aparece primeiro, seguida das
setas e do carregamento do catálogo em segundo plano. Cada conta tem um cache em memória.
A #20 integra o seletor de pasta local com diálogo nativo (`JFileChooser` com
`DIRECTORIES_ONLY`), mantendo a digitação manual e o caminho atual quando o usuário cancela.
Na #21, o formulário permite escolher **Bidirecional** (padrão) ou **Somente download**
na criação e na edição. O cartão mostra a direção salva. Na #23, **Sincronizar agora** executa
as transferências do vínculo escolhido. [Guia de mapeamentos](docs/MAPEAMENTOS.md)

### 4.3 Dashboard

**Propósito:** Visão geral do estado da sincronização.

```
┌──────────────────────────────────────────┐
│  📦 Total sincronizado: 4.2 GB           │
│  📁 2 mapeamentos configurados           │
│  🟢 Última sincronização: 5 min atrás    │
│                                          │
│  ┌────────────────────────────────────┐  │
│  │ ☁️ Nuvem → ~/nuvem                 │  │
│  │ 🟢 OK — 12:05                     │  │
│  ├────────────────────────────────────┤  │
│  │ ☁️ Fotos → ~/fotos                 │  │
│  │ 🔴 Erro — 3 arquivos pendentes     │  │
│  └────────────────────────────────────┘  │
└──────────────────────────────────────────┘
```

### 4.4 Tela de Sincronização (Progresso)

**Propósito:** Mostrar o que está sendo sincronizado no momento.

```
┌──────────────────────────────────────────┐
│  🔄 Sincronizando Nuvem...               │
│                                          │
│  ████████████░░░░░░░  67%               │
│  relatorio.pdf ✓                         │
│  planilha.xlsx ⏳ 2.3 MB/s              │
│  fotos/ferias.jpg ⏳                     │
└──────────────────────────────────────────┘
```

### 4.5 Histórico

**Propósito:** Mostrar todas as operações de download/upload realizadas.

```
┌──────────────────────────────────────────┐
│  Filtro: [Conta ▼] [Tipo ▼]             │
│                                          │
│  ↓ relatorio.pdf                2.1 MB   │
│     12:05 · Sucesso                      │
│  ↑ foto_perfil.jpg              0.5 MB   │
│     11:58 · Sucesso                      │
│  ↓ docs/apresentacao.pptx       5.0 MB   │
│     11:45 · Falhou (erro de rede)        │
└──────────────────────────────────────────┘
```

- Filtros por: conta, direção (download/upload), status (sucesso/falha/pulado)
- Cada linha: ícone de direção, nome do arquivo, tamanho, horário, status
- Scroll infinito ou paginação conforme volume

### 4.6 Gerenciamento de Contas

**Propósito:** Gerenciar múltiplas contas Google.

```
┌──────────────────────────────────────────┐
│  🔵 allan@gmail.com           [Padrão]   │
│     Última sinc: 12:05                   │
│     [Sair da conta]                      │
│  ────────────────────────────────────    │
│  🔵 trabalho@empresa.com                 │
│     Última sinc: ontem                   │
│     [Sair da conta]                      │
│  ────────────────────────────────────    │
│  [+ Adicionar conta]                     │
└──────────────────────────────────────────┘
```

- Listar contas com email, avatar, status da última sincronização
- Definir uma única conta padrão como preferência visual; remover a padrão não elege substituta
- Remover conta (saída local confirmada): conta/tokens, mapeamentos e histórico numa transação;
  preservar arquivos e demais contas. Revogação no Google pertence à #42.
- Adicionar nova conta (abre fluxo OAuth)

### 4.7 Configurações

**Propósito:** Preferências gerais do aplicativo.

Na #30, Docs, Sheets e Slides terão grupos independentes de caixas de seleção.
A #15 fornece as opções anunciadas pela conta em `about.exportFormats`. Word, Excel
e PowerPoint são os padrões iniciais. Cada seleção salva será aplicada quando o
arquivo sincronizar. Um formato que deixar de ser aceito continuará identificado
como indisponível enquanto estiver marcado.

```
┌──────────────────────────────────────────┐
│  Sincronização automática:               │
│  Intervalo: [5 min ▼]                    │
│  [✓] Iniciar com o sistema               │
│                                          │
│  Notificações:                           │
│  [✓] Ao concluir sincronização           │
│  [ ] Ao falhar                           │
│                                          │
│  Limpeza:                                │
│  Manter histórico por: [30 dias ▼]       │
│  [Limpar histórico agora]                │
└──────────────────────────────────────────┘
```

---

## 5. Arquitetura

### 5.1 Estrutura de Diretórios

```
go-drive-sync/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── PLAN.md
├── src/
│   └── main/
│       ├── kotlin/com/godrivesync/
│       │   ├── Main.kt
│       │   ├── App.kt
│       │   ├── data/
│       │   │   ├── db/
│       │   │   │   ├── Database.kt
│       │   │   │   ├── tables/
│       │   │   │   │   ├── AccountsTable.kt
│       │   │   │   │   ├── FolderMappingsTable.kt
│       │   │   │   │   ├── SyncFileTables.kt
│       │   │   │   │   └── SyncHistoryTable.kt
│       │   │   │   └── repositories/
│       │   │   │       ├── AccountRepository.kt
│       │   │   │       ├── MappingRepository.kt
│       │   │   │       ├── SyncStateRepository.kt
│       │   │   │       └── HistoryRepository.kt
│       │   │   └── models/
│       │   │       ├── Account.kt
│       │   │       ├── FolderMapping.kt
│       │   │       ├── FileBinding.kt
│       │   │       ├── SyncDirection.kt
│       │   │       └── SyncHistoryEntry.kt
│       │   ├── drive/
│       │   │   ├── auth/
│       │   │   │   └── OAuthManager.kt
│       │   │   ├── api/
│       │   │   │   └── DriveApiClient.kt
│       │   │   └── sync/
│       │   │       ├── SyncEngine.kt
│       │   │       ├── SyncPlanner.kt
│       │   │       ├── SyncPlan.kt
│       │   │       └── FileHandler.kt
│       │   └── ui/
│       │       ├── theme/
│       │       │   └── Theme.kt
│       │       ├── components/
│       │       │   ├── Sidebar.kt
│       │       │   ├── ProgressBar.kt
│       │       │   └── common/
│       │       └── screens/
│       │           ├── login/
│       │           │   ├── LoginScreen.kt
│       │           │   └── LoginViewModel.kt
│       │           ├── dashboard/
│       │           │   ├── DashboardScreen.kt
│       │           │   └── DashboardViewModel.kt
│       │           ├── mappings/
│       │           │   ├── MappingsScreen.kt
│       │           │   └── MappingsViewModel.kt
│       │           ├── sync/
│       │           │   ├── SyncScreen.kt
│       │           │   └── SyncViewModel.kt
│       │           ├── history/
│       │           │   ├── HistoryScreen.kt
│       │           │   └── HistoryViewModel.kt
│       │           ├── accounts/
│       │           │   ├── AccountsScreen.kt
│       │           │   └── AccountsViewModel.kt
│       │           └── settings/
│       │               ├── SettingsScreen.kt
│       │               └── SettingsViewModel.kt
│       └── resources/
└── gradle/
    └── wrapper/
```

### 5.2 Fluxo de Sincronização (SyncEngine)

```
SyncEngine (corrotina principal)
  │
  ├── Para cada conta:
  │     │
  │     ├── Para cada mapeamento (pasta nuvem → pasta local):
  │     │     │
  │     │     ├── 1. Listar arquivos remotos (files.list + folderId query)
  │     │     ├── 2. Listar arquivos locais (java.io.File.walk)
  │     │     ├── 3. Comparar (nome + modifiedTime + tamanho):
  │     │     │     ├── remote mais novo → download
  │     │     │     ├── local mais novo → upload (se bidirecional)
  │     │     │     ├── só no remoto, visto pela primeira vez → download
  │     │     │     ├── excluído localmente desde a última sync → remover no Drive (binário, se bidirecional e sem conflito)
  │     │     │     └── só no local → upload (se bidirecional)
  │     │     ├── 4. Executar operações em paralelo (corrotinas)
  │     │     └── 5. Registrar no sync_history
  │     │
  │     └── Polling: changes.list (usando pageToken incremental)
  │
  └── Aguardar intervalo configurado → repetir
```

A #17 fornece `DriveChangeTracker.poll` para uma rodada por conta. Na primeira
rodada ele obtém a posição do Drive antes de chamar a varredura inicial fornecida
pelo motor. Após o retorno dela, confirma a posição e lê as mudanças acumuladas.
Nas seguintes, parte da posição salva. Só confirma a posição final depois que o
consumidor processa todo o lote. A #24 integrará o agendamento dessa operação.
[Contrato do cliente](docs/CLIENTE-DRIVE.md#ler-mudanças-incrementais)

Na #22, `SyncEngine.compare` lê as duas árvores por mapeamento habilitado da
conta e consulta os vínculos confirmados no H2. `SyncPlanner` compara versões
e reserva destinos. Cada `SyncPlan` lista as operações, os conflitos e as saídas
indisponíveis sem executar transferências. [Contrato e exemplos](docs/CLIENTE-DRIVE.md#comparar-pastas-com-o-syncengine)

Em um mapeamento bidirecional, se o usuário renomear um binário local de `A.pdf`
para `B.pdf`, a #22 trata o desaparecimento do caminho antigo e a presença do
novo como exclusão e criação. A exclusão exige que uma sincronização anterior
tenha confirmado `A.pdf` nos dois lados. A comparação dispensa inferir identidade
por identificador local, evento de renomeação ou conteúdo idêntico.

A #23 envia o item antigo à lixeira pelo ID remoto confirmado e faz upload de `B.pdf`
como novo item, com outro `fileId`. A retomada após falha parcial deve evitar
duplicatas. A #24 verificará as mudanças locais mesmo após reinício e com
`changes.list` vazio. Alterações concorrentes seguem a política de conflitos da #25.
O efeito dessa regra no Drive se limita a arquivos binários em mapeamentos bidirecionais.

Para originais nativos, a #22 acompanha cada saída por conta, mapeamento, ID do
Drive e formato. A #23 executa uma operação por saída. Ao sincronizar um arquivo,
o motor atualiza os formatos marcados e remove as cópias geradas dos formatos
desmarcados. A #24 aplicará alterações de preferência mesmo com o original inalterado.
Uma recusa do Drive preserva a última cópia íntegra. A #28 gravará a falha por
formato no H2 e a #29 a apresentará no histórico.

A #23 acrescenta `SyncEngine.synchronize`. A janela dispara uma rodada manual
por mapeamento habilitado. `SyncQueue` distribui os itens entre até três consumidores
por padrão, e `SyncExecutor` revalida os destinos antes da escrita. O rodapé observa
o progresso e oferece cancelamento. A recuperação da V4 precede a próxima comparação.
[Execução, eventos e cancelamento](docs/CLIENTE-DRIVE.md#executar-a-fila)

### 5.3 Lógica de Download por Tipo de Arquivo

| Tipo | Método | Comportamento |
|---|---|---|
| Arquivo binário (.pdf, .jpg, .zip, etc.) | `files.get?alt=media` | Download normal, byte a byte |
| Google Docs | `files.export` por MIME selecionado | Padrão Word (.docx). Outras opções incluem PDF, EPUB e ODT. |
| Google Sheets | `files.export` por MIME selecionado | Padrão Excel (.xlsx). ODS preserva a planilha e CSV exporta a primeira aba. |
| Google Slides | `files.export` por MIME selecionado | Padrão PowerPoint (.pptx). Outras opções incluem PDF e ODP. |

Na #15, `DriveApiClient.listExportFormats()` retorna o catálogo da conta e
`FileHandler.exportFile` grava uma dessas saídas com a mesma publicação atômica
do download binário. O contrato distingue a ausência do formato no catálogo da
recusa durante a transferência. [Guia do cliente Drive](docs/CLIENTE-DRIVE.md#exportar-um-documento-nativo)

### 5.4 Regra de Direção por Tipo

Na #21, `SyncDirectionPolicy` recebe a direção do mapeamento e os formatos selecionados
por tipo de documento. A comparação da #22 fornece os caminhos das cópias gerenciadas
para excluir essas saídas de uploads e de exclusões no Drive, mesmo em modo bidirecional.

| Tipo de arquivo | Download (nuvem → local) | Upload (local → nuvem) |
|---|---|---|
| Arquivos binários | ✅ | ✅ (se bidirecional) |
| Arquivos nativos Google | ✅ (via export) | ❌ (não suportado — converteria para arquivo comum, perdendo vínculo com o original) |

### 5.5 Preparação do OAuth Desktop (issue #6)

O procedimento está em [Google Cloud e OAuth Desktop](docs/GOOGLE-CLOUD-OAUTH.md).
O mantenedor confirmou a conclusão do roteiro no Console em 13/11/2026. O JSON
Desktop foi conferido localmente, com permissão `600` e exclusão do Git; as
configurações do Console foram confirmadas pelo mantenedor. O teste de login
é feito pela tarefa `oauthLogin` da issue #7. As decisões para essa preparação são:

- Habilitar a Drive API e criar um cliente OAuth **Desktop app**, com consentimento
  **Externo**, publicação em **Teste** e cadastro das contas de teste.
- Declarar o escopo `drive` para a sincronização de pastas existentes; ele permite
  acesso a todo o Drive autorizado. A justificativa e os limites estão no guia.
- Guardar `credentials.json` na raiz local do repositório, ignorado pelo Git e fora
  dos recursos empacotados. O OAuthManager da issue #7 lê esse arquivo ao autorizar.
- Usar callback loopback no OAuthManager; os campos de origem JavaScript e redirect
  URI autorizado citados na issue #6 são de clientes Web e não se aplicam ao Desktop.
  A issue #7 usa PKCE S256 e state por tentativa; a criptografia dos tokens pertence à issue #8.

### 5.6 OAuthManager (issue #7)

`drive/auth/OAuthManager.kt` coordena uma autorização suspensa, independente de Compose.
Lê o JSON Desktop externo, abre o navegador do sistema e recebe o callback em
`http://127.0.0.1:<porta-livre>/callback`. Cada tentativa gera state e verifier
aleatórios; o challenge usa SHA-256. O escopo é `drive`, com acesso offline e
consentimento/seleção de conta explícitos. O mesmo redirect é enviado na troca do código.

O servidor HTTP e o cliente HTTP são do JDK. O receptor próprio permite validar state,
rejeitar callbacks ambíguos e controlar o ciclo de vida; o cliente assíncrono permite
cancelar o POST sem bloquear a UI. Não são adicionadas dependências ao projeto.
O limite padrão do fluxo é cinco minutos, incluindo callback e troca; o POST tem
timeout de 30 segundos e conexão de 15 segundos. O listener fecha em todos os desfechos.

O retorno `OAuthCredentials` contém ambos os tokens e expiração como `Instant` UTC,
somente em memória. Nenhum token é gravado pelo fluxo. Falhas têm categoria e mensagem
local sem conteúdo remoto; o resultado omite tokens no `toString`. O diagnóstico
`./gradlew oauthLogin` testa autorização sem iniciar banco ou UI. Testes automáticos
usam configuração fictícia e HTTP local, sem conta Google.

Criptografia/persistência e identificação estão no serviço da issue #8, descrito abaixo.
Renovação está na camada da issue #9; integração com as telas está na issue #10,
descrita abaixo. O guia OAuth detalha o contrato, o teste real e a diferença entre receber
o callback e concluir a troca de tokens.

### 5.7 Contas e tokens criptografados (issue #8)

`AccountAuthorizationService` coordena OAuthManager → `about.get?fields=user(emailAddress)`
→ AES-256-GCM → AccountRepository. Uma autorização do mesmo e-mail substitui somente
tokens e expiração, preservando ID, preferência, criação, última sincronização e vínculos.
`listAccounts()` projeta `SavedAccount` sem tokens; `loadCredentials(id)` decifra apenas
em memória e devolve a validade UTC. O AccountCredentialManager da issue #9 trata
vencimento/renovação nas operações autenticadas.

`TokenCipher` usa envelope v1 com IV aleatório de 96 bits, tag de 128 bits e contexto
autenticado que vincula cifra ao e-mail/finalidade. `LocalTokenKeyStore` cria a chave
aleatória em `~/.go-drive-sync/token-key-v1`, separada do H2, sob permissões restritas.
Só cria chave ausente quando não há contas; dados inválidos/permissões amplas falham
explicitamente. O modelo de proteção e backup estão em [Tokens e contas](docs/TOKENS-E-CONTAS.md).

`token_expiry` continua TIMESTAMP(9), com convenção UTC explícita; os demais timestamps
mantêm o contrato anterior. Não há alteração no esquema ou nas migrações aplicadas.
`oauthAccountLogin` permite validar persistência/recuperação manualmente; `oauthLogin`
continua sem banco. A issue #10 conecta esse serviço à interface. Testes usam H2, chave e HTTP temporários.

### 5.8 Renovação automática (issue #9)

`AccountCredentialManager` usa `Credential`/`RefreshTokenRequest` oficiais com tokens
recuperados pelo serviço. Cada operação executa em IO, lê as credenciais atuais e
recebe um `HttpRequestInitializer` para o SDK. Renova antes do vencimento (margem de
60 s) e repete uma chamada HTTP 401 no máximo uma vez, se o conteúdo for reproduzível.
Desde a #23, o manager compartilhado serializa somente a renovação de cada conta.

O novo token só é usado após persistência criptografada. A comparação transacional
com a fotografia original impede sobrescrever um login posterior ou recriar conta
removida. Refresh omitido é preservado; rotação é salva. Não há mudança de esquema.
`invalid_grant` sinaliza necessidade de re-login; falhas temporárias/configuração
são separadas e não apagam contas. `reauthorize(id)` exige a mesma identidade Google.

As issues #9 e #12 tinham dependência circular. Esta etapa entrega a camada reutilizável
e valida HTTP 401 por servidor local; `DriveApiClient` integra essa camada na #12. A UI da #10
reutiliza essa camada. `oauthRefreshCheck` consulta `about.get` e, com `--reauthorize`, recupera
o acesso pelo OAuth existente quando necessário. Contratos e testes estão no
[guia de renovação](docs/RENOVACAO-DE-TOKENS.md).

### 5.9 Conexão automática de todas as contas (issue #10)

`LoginViewModel` restaura todos os `SavedAccount` em um `StateFlow`, sem tokens.
Sem contas, abre apresentação em Contas; com contas, abre Dashboard sem aguardar rede.
`LoginScreen` envia eventos de adicionar, reconectar, cancelar, verificar novamente e ver mapeamentos.
O contexto de mapeamentos é apenas um ID visual no App; não restringe quais contas estão conectadas.
Após OAuth salvo, a existência de mapeamentos decide entre Dashboard e Mapeamentos.

`Main` compartilha serviço de autorização e manager de credenciais durante a janela.
`GoogleAccountProfileClient` consulta `about.user(emailAddress,photoLink)` com renovação automática,
confere a identidade e publica resultados independentes por conta, com até três consultas simultâneas.
Foto ausente/falha usa inicial do e-mail; miniaturas ficam em memória, sem nova coluna/migração.
As fotos usam HTTPS público dos hosts Google de imagem, sem Bearer ou redirects e com limites de recursos.

Falhas temporárias não abrem navegador, não apagam contas e não impedem as outras verificações.
`REAUTHORIZATION_REQUIRED` oferece Reconectar, exigindo a mesma identidade Google.
Cancelar OAuth reconcilia a lista local caso um commit já tenha ocorrido; fechar a janela cancela o scope.
A #23 executa a sincronização manual. O agendamento pertence à #24. A bandeja está prevista na #32 e as preferências de execução na #30.
Guia de uso, limites e validação: [Conexão de contas](docs/LOGIN-E-CONTAS.md).

### Gerenciamento de contas (issue #11)

`AccountsScreen` e `AccountsViewModel` acrescentam confirmação de saída e escolha da padrão,
reutilizando login, perfis e avatares da #10. Cartões compactos agrupam identidade, metadados
e botões com ícones em linhas adaptáveis. A confirmação usa linguagem simples, destaca a
conta e preservação dos arquivos, com Cancelar contornado e Sair da conta preenchido.
`SavedAccount` inclui `lastFullSync`, já existente
no esquema, para exibir data ou “Ainda não sincronizada”. Não há nova migração/dependência.
`LoginViewModel` mantém a fonte única de contas e serializa gerenciamento com OAuth/releitura.

`AccountManagementService` executa em IO. A saída confirmada usa `deleteWithRelatedData`,
que remove histórico, mapeamentos e conta na mesma transação sob o lock do repositório.
O CRUD restritivo continua disponível; arquivos, chave compartilhada e outras contas são
preservados. Revogação remota permanece na #42. Falha faz rollback e permite tentar novamente.
A remoção cancela o perfil da conta e descarta respostas atrasadas, sem eleger outra padrão.

A padrão define apenas o contexto visual inicial de Mapeamentos. Seleção explícita prevalece;
ao remover o contexto, usa a padrão restante ou primeira conta. Sem contas, retorna à apresentação.
Transação local e publicação terminam juntas mesmo ao fechar a janela; OAuth/rede são canceláveis.
Documentação e roteiro de validação: [Contas](docs/LOGIN-E-CONTAS.md).

### Cliente base do Drive (issue #12)

`drive/api/DriveApiClient.kt` aceita Account persistida ou a fábrica `fromSavedAccount`,
mas guarda apenas ID e o manager compartilhado. Cada chamada recupera os tokens atuais,
constrói Drive dentro de `AccountCredentialManager.execute` e devolve dados materializados.
Renovação, gravação cifrada, isolamento e limite de repetição de 401 seguem a #9.
Credential/Gson e SDK já existentes bastam, sem outra pilha OAuth/JSON ou migração.

`listFilesPage` faz uma consulta básica por página com ID, nome, MIME type, continuação
opaca e indicador de busca incompleta. Exclui lixeira e itens de Shared Drives; usa
corpus do usuário, podendo incluir itens compartilhados fora de Shared Drives.
Não percorre pastas nem transfere arquivos. `driveApiCheck` valida uma página da
conta salva sem exibir nomes de arquivos ou tokens e sem abrir navegador.
Os testes usam SDK real, transporte HTTP simulado e H2/chave temporários.
Contrato e diagnóstico: [Cliente Drive](docs/CLIENTE-DRIVE.md).

### 5.10 Falha de inicialização e avaliação de concorrência

Antes do Compose, `initializeDesktopDatabase` apresenta um aviso Swing e retorna null
quando o banco não pode ser preparado. Main aguarda a confirmação e encerra com status 1.
O código H2 90020, inclusive em causas/cadeias JDBC, produz a orientação para fechar
outra instância ou desconectar ferramentas como DBeaver. Outras falhas recebem texto
distinto. Sem ambiente gráfico, a mensagem sanitizada permanece disponível no terminal.

O modo H2 embarcado continua vigente. A issue #47, na M8: Segurança e Logs, avaliará
acesso simultâneo ao banco e, separadamente, se múltiplas instâncias do aplicativo
serão permitidas e como coordená-las ou bloqueá-las. O aviso atual não implementa
instância única nem habilita `AUTO_SERVER`.

---

## 6. Endpoints da Google Drive API Utilizados

| Funcionalidade | Endpoint | Descrição |
|---|---|---|
| Listar arquivos | `GET /files?q='folderId' in parents` | Lista conteúdo de uma pasta |
| Baixar arquivo | `GET /files/{id}?alt=media` | Download de arquivo binário |
| Consultar formatos de exportação | `GET /about?fields=exportFormats` | Lista os MIME de saída por tipo de origem para a conta |
| Exportar arquivo nativo | `GET /files/{id}/export?mimeType=...` | Converte Docs/Sheets/Slides |
| Reservar ID | `GET /files/generateIds` | Reutilizar a identidade em novas tentativas |
| Consultar por ID | `GET /files/{id}` | Conferir versão, pasta, conteúdo e lixeira |
| Enviar arquivo | `POST /files` ou `PATCH /files/{id}` | Criar ou atualizar com envio direto ou retomável |
| Mover para a lixeira | `PATCH /files/{id}` com `trashed=true` | Retirar apenas o item confirmado |
| Detectar mudanças | `GET /changes?pageToken=...` | Sincronização incremental |
| Informações da conta | `GET /about?fields=storageQuota` | Espaço usado/disponível |
| Criar pasta | `POST /files` com mimeType folder | Para uploads que precisam de pasta nova |

### Por que polling e não webhook?

O endpoint `changes.watch` exige uma URL pública com HTTPS (webhook) para receber notificações push. Um app desktop não possui URL pública. A alternativa recomendada pela Google é **polling** via `changes.list` a cada N minutos. Com 3 contas e intervalo de 5 minutos, são ~864 chamadas/dia — muito abaixo do limite de 12.000/100s.

---

## 7. Funcionalidades Fora do Escopo (MVP)

- Suporte a Shared Drives (apenas My Drive no MVP)
- Sincronização seletiva por tipo/extensão de arquivo
- Agendamento por horário específico (apenas intervalo fixo)
- Criptografia de arquivos locais
- Suporte mobile (Android/iOS)

---

## 8. Avisos de Implementação

1. **Os tokens OAuth devem ser criptografados** em disco (access_token + refresh_token). Não salvar em plain text.
2. **Conflitos de sincronização:** Se um arquivo for modificado nos dois lados entre sincronizações, a versão do Drive prevalece, e o arquivo local é renomeado com sufixo `_conflict`.
3. **Arquivos deletados:** Se um arquivo existe localmente mas não está mais no Drive, considerar: deletar local (padrão) ou mover para uma pasta `_removed`.
4. **Arquivos grandes:** Usar upload resumable (chunked) para arquivos > 5 MB.
5. **Throttling:** Respeitar rate limits da API com backoff exponencial em caso de 403/429.
6. **Primeira sincronização:** Será sempre completa (full scan), pois não há pageToken ainda.

---

## 9. Histórico de Decisões

| Data | Decisão | Motivo |
|---|---|---|
| 2026-10-30 | Banco H2 (não SQLite) | 100% Java, sem binário nativo, facilita empacotamento cross-platform |
| 2026-10-30 | Exposed DSL (não DAO) | Mais controle sobre SQL, menos overhead que ORM completo |
| 2026-10-30 | Compose Multiplatform (não JavaFX) | Nativo Kotlin, visual moderno, futuro do ecossistema JetBrains |
| 2026-10-30 | Java 25 LTS | LTS = estabilidade e suporte prolongado |
| 2026-10-30 | Polling (não webhook) | App desktop não tem URL pública para receber push notifications |
| 2026-10-30 | Nome: Go Drive Sync | Padrão "Go Drive X", curto e descritivo |
| 2026-10-30 | Usar PRs (não commits diretos no main) | Histórico limpo, 1 PR = 1 issue, main sempre funcional |
| 2026-11-08 | Flyway para migrações SQL versionadas; Exposed para acesso aos dados | Atualizar instalações existentes com histórico e validação de checksums; decisão aprovada pelo mantenedor |
| 2026-11-08 | Apresentar plano e aguardar aprovação antes de implementar | Permitir revisar escopo e abordagem; regra permanente em AGENTS.md, versionada com o projeto |
| 2026-11-10 | Documentar OAuth Desktop, callback loopback e JSON externo aos recursos | Preparar a issue #6 com roteiro manual; configuração do Console será executada posteriormente pelo mantenedor |
| 2026-11-13 | Registrar conclusão do roteiro pelo mantenedor e conferência local do JSON Desktop | Encerrar a pendência manual da preparação; login real será validado com o OAuthManager da issue #7 |
| 2026-11-16 | Restaurar todas as contas automaticamente, sem "Entrar" nem conta ativa exclusiva | Esclarecimento aprovado na #10: selecionar conta serve à visualização; sincronização futura atende todas as contas e mapeamentos habilitados |
| 2026-11-17 | Informar banco ocupado antes de encerrar; adiar decisões de concorrência para #47/M8 | Explicar a falha de abertura ao usuário sem alterar agora o modo do H2 ou a política de instâncias |
| 2026-11-25 | Tratar a renomeação local de binário como exclusão e criação no Drive em mapeamentos bidirecionais (#22–#24) | Um nome novo no computador pode corresponder a outro arquivo, inclusive com conteúdo idêntico ao anterior. |
| 2027-01-01 | Manter `synced_files` e `exported_files` no H2 por mapeamento (#22) | Distinguir primeira leitura de exclusão local após reinício e preservar a versão de cada formato mesmo ao limpar o histórico. |
| 2027-01-02 | Reservar IDs e persistir intenções antes de efeitos externos na #23 | Recuperar transferências interrompidas sem duplicar arquivos nem depender do histórico. |

---

## 10. Workflow de Desenvolvimento

### Regra Principal

**NUNCA commitar direto no `main`.** Toda alteração deve ser feita em uma branch específica e submetida via Pull Request.

### Fluxo Padrão

```
1. Issue no GitHub define a tarefa
2. Ler AGENTS.md, PLAN.md e a issue; apresentar plano e aguardar aprovação do usuário
3. Criar branch: feat/<issue-number>-<descrição-curta> (ou continuar a branch da mesma issue)
4. Implementar, documentar e validar o plano aprovado
5. Commit e push da branch para o GitHub
6. Abrir/atualizar Pull Request (com "Closes #<issue>" na descrição)
7. Usuário revisa e faz o merge; pode excluir a branch após integrar
8. Issue fecha automaticamente ao mergear
```

### Nomes de Branch

```
feat/1-scaffold          # features
fix/42-upload-timeout    # correções de bugs
```

### Padrão de Mensagens de Commit

Usar commits atômicos com mensagens claras:

```
git commit -m "configura gradle com compose multiplatform desktop"
git commit -m "cria Main.kt com janela compose vazia"
git commit -m "adiciona dependências: exposed, h2, koin"
```

### Exemplo Completo

```bash
# Issue #1: Scaffold Gradle + Compose
# Primeiro: apresentar o plano e aguardar a aprovação conforme AGENTS.md.
git checkout main && git pull
git checkout -b feat/1-scaffold
# ... implementar ...
git add -A && git commit -m "cria estrutura base do projeto gradle"
git push origin feat/1-scaffold
# Abrir PR no GitHub com título: "1.1 - Scaffold Gradle + Compose Multiplatform"
# Descrição do PR: "Closes #1"
```

### Configuração Recomendada no GitHub

No repositório, ir em **Settings → General → Pull Requests** e marcar:
- [x] **Automatically delete head branches** (remove branch após merge)

## 11. Documentação obrigatória

Todo código autoral deve ser documentado em português, junto da implementação.
O mantenedor vem de Java/Swing e está aprendendo Kotlin/Compose: usar KDoc em classes,
enums, funções e composables, inclusive privados, e comentários nos blocos que
explicam estado, recomposição, layouts, callbacks, efeitos, corrotinas e decisões.
Documentar também configurações Gradle e manter README e docs/ atualizados.
Não é necessário repetir cada linha, comentar imports nem modificar wrappers gerados.
Os critérios completos ficam em AGENTS.md e fazem parte da definição de tarefa concluída.

Guias: [Compose para quem vem de Swing](docs/COMPOSE-PARA-QUEM-VEM-DE-SWING.md)
e [Pull Requests](docs/PULL-REQUESTS.md). O merge continua reservado ao usuário.
