# DECISIONS: registro curto de decisões do KN

Formato: **o quê**, **por quê**, **status**. Decisões marcadas como *pendente* dependem do Kellvyn.

**D1. Sem pesos ou serviços de terceiros como cérebro.** Pedido explícito do proprietário; o KN é feito do zero. *Decidido.*

**D2. O treino do app usa teacher forcing.** O PR #35 já implementa em Kotlin (uma passada por janela de resposta, épocas embaralhadas, cache do RoPE, testes de equivalência e de gradiente). *Implementado em rascunho; falta validar no CI.*

**D3. Corpus semente autoral com famílias de paráfrases e uma resposta fixa por intenção.** O portão comportamental exige acerto exato em TEST sorteado por hash. Custo: o modelo decora intenções. *Decidido como ponto de partida; ver T9.*

**D4. "Passar nos portões" não significa "entender".** Os portões medem paráfrases de intenções vistas. O brief e o README dizem isso explicitamente, para ninguém vender o checkpoint como inteligência geral. *Decidido.*

**D5. Treino em GPU de terceiros (rodando o código e os dados do projeto).** Sem GPU, o teto prático é ~2 milhões de parâmetros. *Pendente: decisão do Kellvyn.*

**D6. Código `Specialist*`, `AgentLab*`, `AgentCreation*` (~210 KB, 26% do pacote).** Pode contradizer a regra "uma única IA". *Pendente: auditoria (T7).*

**D7. Direitos do corpus semente.** Escrito para o projeto a pedido do proprietário e declarado `OWNER_CREATED`. *Pendente: confirmação do Kellvyn.*

**D8. O simulador em Python é só bancada de experimento.** Não entra no app, não substitui os testes em Kotlin e não é prova de comportamento no aparelho. *Decidido.*

**D9. O treino em Kotlin usa taxa de aprendizado com aquecimento e queda em cosseno.** Medido no simulador: com a taxa constante, um passo por exemplo dá 39% de acerto exato em 20 épocas; com aquecimento e queda, 93,9% em 6 épocas (384 merges, lr 0,006), dentro do orçamento atual de 100 mil tokens-alvo. O lote é secundário e o teto de passos **não precisa mudar**. Implementado em `work/kn-lr-schedule-20261219` como opção (`CONSTANT` continua o padrão, então nada existente muda). *Falta compilar e medir em Kotlin.*

**D10. Executor externo "Capy" (PRs #40 e #41) para recuperar o trabalho de engenharia por GitHub Actions.** Não entra no runtime do KN, mas é um serviço externo de agente de IA, o que pode contrariar "sem agentes de terceiros". Exige segredo e autorização de app externo. *Pendente: decisão do Kellvyn (T7).*
