# KN-004 — Terminal do Laboratório

## Estado

A branch feature/kn004-lab-terminal-20261217 adiciona a primeira implementação de um terminal interno. O item Terminal que já existe na navegação principal passará a abrir uma Activity nativa do Android. Nenhum desenho ou geometria da tela principal será alterado.

A implementação usa somente as bibliotecas terminal-view e terminal-emulator do projeto Termux (não o aplicativo Termux e não termux-shared), para renderização ANSI/VT e sessão PTY. A dependência é fixada na versão 0.118.0.

## O que esta etapa entrega

- PTY real com /system/bin/sh -i executado no aparelho.
- Entrada interativa, saída contínua, sequências ANSI/VT e redimensionamento da área do terminal.
- Seleção, cópia e cola; barra de teclas auxiliares ESC, TAB, CTRL, ALT e setas.
- Até quatro sessões listadas por abertura da Activity; o botão Reiniciar substitui a sessão ativa.
- Histórico de tela limitado a 4.000 linhas por sessão.
- Diretório inicial dedicado em filesDir/kn_lab_terminal/home.
- Aviso explícito antes do primeiro uso e Activity não exportada.
- Encerramento controlado dos processos ao sair da Activity.
- Pré-verificação da reflexão usada pela implementação PTY para evitar a tentativa de inicialização quando o acesso ao descritor não estiver disponível.

## Limites explícitos

Esta primeira versão é um terminal real, mas ainda não é uma IDE Android completa. A shell é a shell do Android. Não instala automaticamente Bash, Python, Git, Gradle, JDK, NDK, kotlinc ou um SDK Android completo. O PATH inicial contém apenas /system/bin e /system/xbin.

A sessão executa com o mesmo UID do aplicativo. Não é root e não ultrapassa o sandbox do Android, mas pode ler, modificar ou apagar arquivos privados do próprio KN. O primeiro uso exige consentimento explícito.

As sessões desta primeira versão vivem enquanto a Activity permanece aberta. A persistência em segundo plano, a toolchain de desenvolvimento e a ponte de execução direta com ChatGPT são etapas separadas e não estão implementadas aqui.

A presença do terminal dentro do APK não cria automaticamente um canal de acesso desta conversa ao aparelho. Uma futura ponte precisará ser autenticada, consentida, auditável e separada do cérebro central. Não expor socket sem autenticação nem presumir que o ChatGPT consegue alcançar localhost do dispositivo.

## Restrições Android consideradas

1. O KN mantém targetSdk 34. Android 10 e versões posteriores impedem apps que miram API 29 ou superior de executar binários armazenados na pasta privada gravável do próprio app (regra W^X). Portanto, copiar uma distribuição Linux ou Termux para filesDir e tentar executá-la não é uma arquitetura válida.
2. Android 14 reforça regras para carregamento dinâmico de código em apps que miram API 34+. Não reduzir o targetSdk nem enfraquecer a segurança do aplicativo para contornar isso.
3. Code on the Go mostra como uma IDE Android offline pode separar a toolchain e o serviço de build em processos próprios, mas fixa targetSdk 28 para superar a restrição W^X. Essa escolha não será copiada para o KN.
4. A implementação de TerminalSession da biblioteca selecionada usa reflexão para envolver um descritor PTY em FileDescriptor. O app verifica previamente se esse acesso está disponível; mesmo assim, a compatibilidade precisa ser verificada no Poco F6 e nos Androids suportados. Não considerar a biblioteca validada em aparelho antes desse teste.

5. A classe `java.io.FileDescriptor.descriptor` usada pelo PTY é uma interface não-SDK. A lista de anotações atual do AOSP Android 16 a classifica como `unsupported`, não como API pública. Isso significa que não está na blocklist nessa lista, mas continua sem garantia de compatibilidade. A pré-checagem da Activity evita a inicialização quando a reflexão falhar; o teste final precisa rodar no HyperOS do Poco F6. Fontes: https://developer.android.com/guide/app-compatibility/restrictions-non-sdk-interfaces e https://android.googlesource.com/platform/prebuilts/module_sdk/art/+/refs/heads/main/current/sdk/hiddenapi/annotation-flags.csv

## Evolução planejada

1. Validar em aparelho real: abertura do PTY, Gboard, teclado físico, Ctrl/Alt, setas, ANSI, rotação, botão voltar, encerramento das sessões e logcat.
2. Adicionar comandos nativos kn para diagnóstico, inventário do workspace, logs e estado de build. Esses comandos devem chamar APIs Kotlin controladas; não concatenar argumentos do usuário em shell.
3. Integrar Git de forma nativa e auditável, sem depender de um executável solto em pasta gravável.
4. Projetar a toolchain Kotlin/Gradle separadamente, respeitando W^X e targetSdk 34, sem cloud paga e sem baixar um pacote executável para filesDir.
5. Adicionar persistência de sessões e uma ponte autenticada para ferramentas externas somente depois da validação do terminal local.

## Critérios de aceitação

- Compilar :app:compileDebugKotlin e :app:assembleDebug.
- Executar testes unitários Android e distinguir falhas preexistentes de regressões novas.
- Instalar e testar no Poco F6 com HyperOS alvo.
- Conferir logcat para NoSuchFieldException, IllegalAccessException, falhas JNI e bloqueios de API não SDK.
- Confirmar que sair da Activity encerra os processos e que o limite de sessões é respeitado.
- Confirmar que nenhuma ferramenta do cérebro central pode invocar shell automaticamente.

## Separação arquitetural

O terminal é uma ferramenta do Laboratório, acessada por ação explícita do usuário. Não é agente, não faz parte do cérebro central e não recebe permissão de execução automática por prompt. Acesso ao repositório, mutação de arquivos e execução de comandos destrutivos são capacidades distintas que precisarão de autorização e trilha de auditoria.