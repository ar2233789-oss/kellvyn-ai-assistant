# DECISIONS: registro curto de decisões do KN

Formato: **o quê**, **por quê**, **status**. Decisões marcadas como *pendente* dependem do Kellvyn.

**D1. Sem pesos ou serviços de terceiros como cérebro.** Pedido explícito do proprietário; o KN é feito do zero. *Decidido.*

**D2. O treino do app deve usar teacher forcing, mini-lote e épocas embaralhadas.** O simulador prova que a perda é idêntica à do treino por token e que o ganho de tempo é grande. *Proposto, não implementado em Kotlin.*

**D3. Corpus semente autoral com famílias de paráfrases e uma resposta fixa por intenção.** O portão comportamental exige acerto exato em TEST sorteado por hash. Custo: o modelo decora intenções. *Decidido como ponto de partida; ver T9.*

**D4. "Passar nos portões" não significa "entender".** Os portões medem paráfrases de intenções vistas. O brief e o README dizem isso explicitamente, para ninguém vender o checkpoint como inteligência geral. *Decidido.*

**D5. Treino em GPU de terceiros (rodando o código e os dados do projeto).** Sem GPU, o teto prático é ~2 milhões de parâmetros. *Pendente: decisão do Kellvyn.*

**D6. Código `Specialist*`, `AgentLab*`, `AgentCreation*` (~210 KB, 26% do pacote).** Pode contradizer a regra "uma única IA". *Pendente: auditoria (T7).*

**D7. Direitos do corpus semente.** Escrito para o projeto a pedido do proprietário e declarado `OWNER_CREATED`. *Pendente: confirmação do Kellvyn.*

**D8. O simulador em Python é só bancada de experimento.** Não entra no app, não substitui os testes em Kotlin e não é prova de comportamento no aparelho. *Decidido.*
