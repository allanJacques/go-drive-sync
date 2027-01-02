# Mapeamentos de pastas

Em **Contas**, clique em **Ver mapeamentos** na conta proprietária da pasta. Confira o e-mail no título. A opção **Mapeamentos** da barra lateral retoma o contexto escolhido. Ao iniciar, o aplicativo usa a conta padrão ou, na ausência dela, a primeira conta salva.

## Cadastrar uma pasta

1. Clique em **+ Novo mapeamento** e abra **Escolher pasta**.
2. Clique na seta à esquerda do ícone para expandir e selecionar a pasta. Recolher um ramo preserva a seleção atual. O indicador circular significa que a consulta ainda está em andamento. Só há seta quando existem subpastas.
3. Para selecionar uma pasta sem expandi-la, clique uma vez no **nome ou ícone**. A marca de seleção e o caminho no topo indicam a escolha. Clique em um trecho do caminho ou use **Voltar à pasta pai** para selecionar um nível anterior. Você também pode escolher **Meu Drive** ou uma pasta vazia.
4. Clique em **Selecionar** ou dê um **duplo clique no nome ou ícone** da pasta desejada. O seletor fecha e o formulário recebe o nome e o ID juntos. O ID fica desabilitado. **Cancelar**, **Esc** e o clique fora da lista preservam a escolha anterior.
5. Informe o caminho absoluto da pasta no computador, por exemplo `/home/usuario/Projetos` no Linux ou `C:\Users\Usuario\Projetos` no Windows, ou clique em **Escolher pasta local** para abrir o diálogo nativo do sistema operacional. O diálogo mostra somente pastas (`JFileChooser` com `DIRECTORIES_ONLY`) e começa no diretório atual quando ele já existe. **Cancelar** ou fechar o diálogo mantém o caminho que estava no campo. Você pode criar uma pasta pelo botão nativo **Nova pasta**. A digitação manual continua disponível.
6. Em **Direção de sincronização**, clique no círculo ou no texto da opção desejada. Em janelas menores, role o formulário para ver as duas opções. Clique em **Salvar** e confira a direção no cartão.

O seletor acompanha a altura da janela, com 12 dp de margem acima e abaixo. O caminho e os botões ficam fixos enquanto a árvore rola. Ao expandir um ramo, a pasta sobe até o topo ou até a lista chegar ao fim. Selecionar pelo nome, recolher um ramo ou receber novos dados mantém a posição sempre que o espaço permite.

Na edição, o seletor tenta mostrar a pasta salva uma vez por abertura. Se você já rolou para outro trecho enquanto o Drive respondia, a lista mantém seu ponto de leitura.

O seletor mostra a árvore de **Meu Drive** da conta escolhida. Arquivos, atalhos, itens da lixeira e Drives compartilhados ficam de fora. O botão **Atualizar pastas** refaz a leitura após mudanças no Drive. Se a leitura falhar, use **Tentar novamente**. Se o acesso tiver expirado e exigir nova autorização, reconecte a conta em **Contas**.

Somente **Salvar** grava o vínculo no H2. A validação local confere os limites do ID e do nome e o formato do caminho absoluto. O seletor de pasta local usa o diálogo nativo do sistema operacional; a escolha retorna um caminho absoluto normalizado, e o campo continua aceitando preenchimento manual.

## Escolher a direção de cada mapeamento

| Opção | O que o motor poderá fazer |
|---|---|
| **↕ Bidirecional** (padrão) | Baixar arquivos do Drive e enviar alterações de arquivos locais independentes, conforme a comparação de versões. |
| **↓ Somente download** | Baixar arquivos do Drive. Alterações e exclusões locais ficam no computador. |

Nos dois modos, as cópias exportadas de Docs, Sheets e Slides seguem apenas do Drive para o computador. Por exemplo, se uma planilha gerar `Dados.ods` e `Dados.csv` e você criar `pessoal.csv` na mesma pasta, só `pessoal.csv` poderá ser enviado no modo bidirecional. O vínculo da cópia com a planilha é o que a identifica, mesmo quando dois arquivos têm a mesma extensão.

## Editar, remover e sincronizar

- **Editar** abre o vínculo com a direção salva. Para mudar apenas a direção, selecione a outra opção e clique em **Salvar**. A conta, a pausa e a data da última sincronização são preservadas. O campo do Drive mostra o nome até o caminho estar disponível no cache. Abra o seletor para localizar a pasta pelo ID ou escolher outra.
- **Cancelar** descarta o rascunho. Se a gravação falhar, a seleção fica disponível para tentar novamente.
- **✕ Remover** pede confirmação e mostra as duas pastas. A confirmação exclui o vínculo cadastrado. Os arquivos locais e remotos e os registros de transferência continuam disponíveis.
- **Sincronizar agora** compara e executa somente o vínculo escolhido. Cadastrar ou editar um vínculo não inicia transferências. Mapeamentos pausados ficam com o comando desabilitado.
- Durante uma rodada, você pode mudar de tela e acompanhar o progresso no rodapé. O cartão ativo bloqueia edição e remoção. Aguarde o fim da rodada para iniciar outra ou clique em **Cancelar**.
- Para retomar, clique novamente em **Sincronizar agora**. Uma chamada já enviada ao Drive pode terminar mesmo após o cancelamento. O motor confere o ID reservado no H2 antes de repetir uma criação.
- Em modo bidirecional, a ausência local de um binário previamente confirmado e inalterado no Drive leva o item remoto à lixeira. Renomear de `A.pdf` para `B.pdf` cria um novo item com outro link. Se a intenção é apenas baixar, use **Somente download**.

A tela **Sincronizar** mostra o último caminho processado e o formato quando houver
uma exportação. O resumo distingue falhas de itens ignorados, como os conflitos.
O histórico persistente por operação será integrado na #28. [Execução da fila](CLIENTE-DRIVE.md#executar-a-fila)

O motor da #22 mantém os vínculos dos arquivos ao mudar a direção, pausar ou
renomear a mesma pasta do Drive. Trocar a pasta local ou escolher outro ID do
Drive reinicia a comparação daquele mapeamento. A nova raiz começa sem
exclusões confirmadas. Os arquivos das pastas anteriores permanecem onde estão.
[Entenda a comparação](CLIENTE-DRIVE.md#comparar-pastas-com-o-syncengine).

## Como a tela atualiza os dados

`DriveFolderTreeCache` guarda um `DriveFolderPickerViewModel` por ID de conta na memória da janela. A primeira abertura do dropdown consulta a raiz e antecipa os filhos em lotes. Enquanto o catálogo completo chega em segundo plano, expandir um ramo permite antecipar o próximo nível. O índice usa IDs para distinguir nomes repetidos. Recolher um ramo preserva a expansão dos descendentes.

Fechar a lista cancela as consultas pendentes. Uma leitura incompleta recomeça na próxima abertura. Uma árvore completa é reutilizada até a atualização manual, a saída da conta ou o encerramento do aplicativo. Consulte o [contrato de listagem de pastas](CLIENTE-DRIVE.md#listar-pastas-para-o-seletor).

`Main` compartilha o `MappingRepository` com o login e cria o `MappingsViewModel` no escopo da janela. Ao entrar em Mapeamentos, o Compose pede a lista da conta selecionada. O modelo executa as transações em `Dispatchers.IO` e publica o estado na thread da interface. Cada abertura tem uma geração própria para que o resultado de uma leitura anterior não apareça em outra conta.

O formulário mantém a direção em memória até **Salvar**. Na criação, `MappingFields.syncDirection` define o valor de `folder_mappings.sync_direction`. Na edição, `updateFolders` grava a direção somente quando a seleção difere da original. Assim, editar as pastas preserva uma mudança de direção feita por outra gravação. A tela usa o resultado relido na mesma transação.

Na remoção confirmada, `removeKeepingHistory` torna nulo o campo `mapping_id` das transferências daquele vínculo e remove o cadastro na mesma transação. O histórico mantém conta, arquivo, direção, data e resultado.
