# KN-004 — Pesquisa de arquitetura do terminal e toolchain

Data da pesquisa: 17/12/2026.
Branch de protótipo: `feature/kn004-lab-terminal-20261217`.

## Conclusão executiva

Um terminal avançado não é um único widget. Deve ser tratado como quatro subsistemas separados:

1. **Terminal/PTY:** emulação VT/ANSI, teclado, sessões, transcrições e entrada/saída interativa.
2. **Shell e comandos:** processo real, diretório de trabalho, ambiente, sinais, limites e permissões.
3. **Toolchain e build:** JDK, Kotlin compiler, Gradle, Android SDK/Build Tools, Git e depuradores.
4. **Integração:** APIs controladas para que o laboratório, e futuramente uma conexão externa autenticada, solicitem operações permitidas.

A primeira entrega neste branch cobre apenas a primeira camada e uma shell mínima do Android. Ela não é uma IDE completa nem instala ferramentas Linux.

## Ferramentas avaliadas

### Termux Terminal Libraries (selecionadas para o PTY inicial)

- Repositório: https://github.com/termux/termux-app
- Documentação de bibliotecas: https://github.com/termux/termux-app/wiki/Termux-Libraries
- Dependência: `com.termux.termux-app:terminal-view:0.118.0`; `terminal-emulator` é transitiva.
- O emulador oferece sessões PTY reais, renderização ANSI/VT, histórico, resize e callbacks de terminal.
- Os mantenedores permitem o uso por apps terceiros sob as licenças aplicáveis. `terminal-view` e `terminal-emulator` são as exceções Apache 2.0; o app Termux em geral é GPLv3. O KN importa somente os dois módulos de terminal, nunca `termux-shared` nem o app Termux.
- Limite: essas bibliotecas são o frontend e o motor do terminal, não uma distribuição de pacotes. Elas não entregam automaticamente Bash, Python, Git, JDK ou Gradle.

### Code on the Go (referência principal para toolchain móvel)

- Site oficial: https://appdevforall.org/code-on-the-go/
- Arquitetura: https://github.com/appdevforall/CodeOnTheGo/blob/stage/ARCHITECTURE.md
- Em 15/12/2026, o site oficial apresentava a release 26.51 (R2), com suporte mobile/offline, Kotlin e Java, build Android no aparelho, JDK 21 e Kotlin 2.3.21.
- A arquitetura descreve o Gradle executando fora do processo da interface via `tooling-api`, um conjunto de módulos de build, shell embutida, JGit e saída de build redirecionada para armazenamento privado do IDE.
- A mesma arquitetura fixa `targetSdk 28` deliberadamente porque níveis mais altos impõem W^X e impedem executar binários armazenados em diretórios graváveis do app. Isso é uma escolha estrutural de CoGo, não um detalhe que possa ser transplantado sem consequências.
- Requisitos publicados de CoGo incluem aproximadamente 3,5 GB de armazenamento mínimo, em torno de 2 GB para assets e 4 GB de RAM livre recomendada. É um ponto de referência para a dimensão de uma toolchain local completa, não uma previsão de consumo do KN.
- Decisão para KN: estudar e reproduzir os conceitos de processo de build separado, Gradle Tooling API, JDK/SDK versionados, JGit, diagnósticos e armazenamento de artefatos. Não copiar a arquitetura completa nem reduzir o `targetSdk 34` do app principal.

### AndroidIDE

- Repositório oficial: https://github.com/AndroidIDEOfficial/AndroidIDE
- O projeto está arquivado e não é mais mantido. Não é adequado como dependência de longo prazo. Serve apenas como referência histórica para IDE móvel, terminal, JDK e SDK.

### JGit

- JGit permite manipular repositórios Git através de Java/Kotlin, sem exigir que um binário `git` seja instalado no `PATH`.
- O Code on the Go usa JGit. Para KN, isso pode cobrir clone, fetch, status, diff, log, branch e commit em uma camada nativa auditável, separada do shell interativo.
- Ainda não foi adicionada dependência JGit: antes será preciso definir credenciais, permissões do workspace, limites de rede e política para push.

### Compilador Android que o KN já possui

- O `LocalAndroidCompiler` atual usa ECJ → D8 → manifesto binário/APK → assinatura e verificação.
- O próprio código declara perfil `JAVA_ANDROID_LIMITED`: aceita projetos Java restritos, sem bibliotecas externas, Kotlin/Compose ou recursos completos do Android Gradle Plugin.
- Isso é um compilador nativo limitado, não Gradle, não JDK geral e não ferramenta de terminal. Mantê-lo não substitui a futura toolchain geral.

## Restrição que governa a arquitetura do KN

O app principal tem `targetSdk 34`. Android 10+ restringe a execução de arquivos binários no armazenamento privado gravável de apps que miram API 29+, e Android 14 exige que arquivos carregados dinamicamente sejam marcados como read-only antes de receber conteúdo.

Fontes oficiais:
- https://developer.android.com/about/versions/14/behavior-changes-14#safer-dynamic-code-loading
- https://developer.android.com/guide/app-compatibility/restrictions-non-sdk-interfaces

Não reduzir o target do KN, não desativar verificações de segurança e não copiar pacotes executáveis para `filesDir` como atalho.

Existe também uma dependência de compatibilidade no PTY: o `TerminalSession` upstream envolve o descritor POSIX em `java.io.FileDescriptor` por reflexão. A anotação atual do AOSP Android 16 classifica `FileDescriptor.descriptor` como `unsupported`; não é uma API SDK e pode mudar, ainda que não esteja na blocklist nessa lista. A Activity faz pré-checagem, mas só o teste no aparelho real confirma o comportamento.

## Arquitetura recomendada para a evolução

### Fase A — terminal PTY (este branch)

- Activity nativa dentro do KN.
- `/system/bin/sh`, sob o UID normal do app.
- Sem root e sem acesso privilegiado.
- Sem execução automática pelo cérebro e sem agentes.
- Confirmação explícita na primeira abertura.
- Sessões limitadas, logs e encerramento dos processos.

### Fase B — comandos de laboratório controlados

Adicionar comandos `kn` que chamem funções Kotlin tipadas, como diagnóstico, listagem de projetos, leitura de logs, checksums, testes e estado do compilador. A entrada não deve ser concatenada em `sh -c`. Operações de escrita, instalação, rede e exclusão terão permissões independentes e trilha de auditoria.

### Fase C — Git e workspace do repositório

Integrar JGit e criar um workspace de checkout separado do diretório de projetos gerados. Começar com leitura, status, diff, log e branches. Clone/fetch/push exigem credenciais e permissões específicas; nunca registrar tokens no histórico do terminal.

### Fase D — toolchain Kotlin/Gradle/Android

Estudar primeiro um runtime de toolchain isolado do app principal. Opções a provar:

- Serviço de build auxiliar em pacote separado e assinado pelo mesmo desenvolvedor, com IPC autenticado e concessão explícita de arquivos. Isso mantém o `targetSdk 34` do KN, mas pode exigir instalação de um companion APK e aumenta a superfície operacional.
- Runtime de build que usa artefatos somente leitura e bibliotecas Java/DEX adequadas ao target 34. A viabilidade precisa ser testada com JDK/Gradle completos, não inferida.
- Adaptar o modelo de serviço out-of-process do Code on the Go, preservando os limites de segurança do KN. Não importar a aplicação CoGo inteira.

Critério de escolha: Gradle real, Kotlin atual, AGP compatível, build offline depois da preparação inicial, logs de progresso, cancelamento, compilação incremental, isolamento de processos, gestão térmica/memória e nenhuma API paga.

### Fase E — conexão externa opcional

O fato de o terminal existir no APK não faz a sessão ChatGPT atual enxergar o shell do telefone. Uma ponte futura precisa ser um conector explicitamente suportado, autenticado, limitado por allowlist e com aprovações por operação. Não expor um shell TCP público, WebSocket sem autenticação ou endpoint genérico de execução de comandos.

## Matriz de validação

| Área | Evidência necessária |
|---|---|
| PTY | Sessão abre e aceita entrada real no Poco F6 |
| Teclado | Gboard, teclado físico, ESC, TAB, CTRL, ALT e setas |
| Terminal | ANSI/VT, cores, redimensionamento e seleção/cópia |
| Lifecycle | Rotação, minimizar, voltar, encerrar e reiniciar sem processos órfãos |
| Segurança | Sem root, Activity não exportada, aviso, shell sem acesso privilegiado |
| Build | Compilação de produção e dos testes, APK verificável em CI |
| Dispositivo | Instalar e executar no HyperOS alvo, inspecionar logcat e temperatura |
| Integração | Confirmar que o cérebro não tem rota para executar shell por prompt |

## Estado atual — sem exagero

- Código PTY inicial adicionado neste branch.
- Dependência e atribuição de licença adicionadas.
- Atalho Terminal da MainActivity redirecionado para a Activity interna; geometria e cores da interface não foram redesenhadas.
- Workflow de CI isolado para compilar Kotlin, compilar fontes de teste e montar APK.
- Nenhum teste no Poco F6 foi realizado nesta sessão.
- Python, Git, JDK, Gradle e Android SDK não estão disponibilizados dentro da shell mínima.
- Nenhuma ponte de execução direta ChatGPT↔telefone foi implementada.