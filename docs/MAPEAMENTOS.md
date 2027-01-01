# Mapeamentos de pastas

Em **Contas**, clique em **Ver mapeamentos** na conta proprietária da pasta. Confira o e-mail no título. A opção **Mapeamentos** da barra lateral retoma o contexto escolhido. Ao iniciar, o aplicativo usa a conta padrão ou, na ausência dela, a primeira conta salva.

## Cadastrar uma pasta

1. Clique em **+ Novo mapeamento** e abra **Escolher pasta**.
2. Clique na seta à esquerda do ícone para expandir e selecionar a pasta. Recolher um ramo preserva a seleção atual. O indicador circular significa que a consulta ainda está em andamento. Só há seta quando existem subpastas.
3. Para selecionar uma pasta sem expandi-la, clique uma vez no **nome ou ícone**. A marca de seleção e o caminho no topo indicam a escolha. Clique em um trecho do caminho ou use **Voltar à pasta pai** para selecionar um nível anterior. Você também pode escolher **Meu Drive** ou uma pasta vazia.
4. Clique em **Selecionar** ou dê um **duplo clique no nome ou ícone** da pasta desejada. O seletor fecha e o formulário recebe o nome e o ID juntos. O ID fica desabilitado. **Cancelar**, **Esc** e o clique fora da lista preservam a escolha anterior.
5. Informe o caminho absoluto da pasta no computador, por exemplo `/home/usuario/Projetos` no Linux ou `C:\Users\Usuario\Projetos` no Windows, ou clique em **Escolher pasta local** para abrir o diálogo nativo do sistema operacional. O diálogo mostra somente pastas (`JFileChooser` com `DIRECTORIES_ONLY`) e começa no diretório atual quando ele já existe. **Cancelar** ou fechar o diálogo mantém o caminho que estava no campo; a pasta pode ser criada pelo botão nativo **Nova pasta**. A digitação manual continua disponível. Clique em **Salvar**.

O seletor acompanha a altura da janela, com 12 dp de margem acima e abaixo. O caminho e os botões ficam fixos enquanto a árvore rola. Ao expandir um ramo, a pasta sobe até o topo ou até a lista chegar ao fim. Selecionar pelo nome, recolher um ramo ou receber novos dados mantém a posição sempre que o espaço permite.

Na edição, o seletor tenta mostrar a pasta salva uma vez por abertura. Se você já rolou para outro trecho enquanto o Drive respondia, a lista mantém seu ponto de leitura.

O seletor mostra a árvore de **Meu Drive** da conta escolhida. Arquivos, atalhos, itens da lixeira e Drives compartilhados ficam de fora. O botão **Atualizar pastas** refaz a leitura após mudanças no Drive. Se a leitura falhar, use **Tentar novamente**. Se o acesso tiver expirado e exigir nova autorização, reconecte a conta em **Contas**.

Somente **Salvar** grava o vínculo no H2. A validação local confere os limites do ID e do nome e o formato do caminho absoluto. O seletor de pasta local usa o diálogo nativo do sistema operacional; a escolha retorna um caminho absoluto normalizado, e o campo continua aceitando preenchimento manual.

## Editar, remover e sincronizar

- **Editar** abre o vínculo salvo. O campo mostra o nome até o caminho estar disponível no cache. Abra o seletor para localizar a pasta pelo ID ou escolher outra. **Cancelar** no formulário descarta o rascunho. A edição preserva a conta, a direção, a pausa e a data da última sincronização.
- **✕ Remover** pede confirmação e mostra as duas pastas. A confirmação exclui o vínculo cadastrado. Os arquivos locais e remotos e os registros de transferência continuam disponíveis.
- **↕ Bidirecional** é a direção inicial. Vínculos de download aparecem como **↓ Somente download**. A escolha de direção pelo formulário está prevista na #21.
- **Sincronizar agora** fica desabilitado enquanto o motor da #23 está em desenvolvimento. Cadastrar um vínculo não inicia transferências.

## Como a tela atualiza os dados

`DriveFolderTreeCache` guarda um `DriveFolderPickerViewModel` por ID de conta na memória da janela. A primeira abertura do dropdown consulta a raiz e antecipa os filhos em lotes. Enquanto o catálogo completo chega em segundo plano, expandir um ramo permite antecipar o próximo nível. O índice usa IDs para distinguir nomes repetidos. Recolher um ramo preserva a expansão dos descendentes.

Fechar a lista cancela as consultas pendentes. Uma leitura incompleta recomeça na próxima abertura. Uma árvore completa é reutilizada até a atualização manual, a saída da conta ou o encerramento do aplicativo. Consulte o [contrato de listagem de pastas](CLIENTE-DRIVE.md#listar-pastas-para-o-seletor).

`Main` compartilha o `MappingRepository` com o login e cria o `MappingsViewModel` no escopo da janela. Ao entrar em Mapeamentos, o Compose pede a lista da conta selecionada. O modelo executa as transações em `Dispatchers.IO` e publica o estado na thread da interface. Cada abertura tem uma geração própria para que o resultado de uma leitura anterior não apareça em outra conta.

A edição grava somente as três colunas do formulário. Na remoção confirmada, `removeKeepingHistory` torna nulo o campo `mapping_id` das transferências daquele vínculo e remove o cadastro na mesma transação. O histórico mantém conta, arquivo, direção, data e resultado.
