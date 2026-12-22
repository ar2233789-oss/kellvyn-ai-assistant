# TASKS: fila do KN

Cada tarefa tem **critério de pronto verificável**. Marque como feita só com evidência (saída de teste, hash, medição).

| # | Tarefa | Critério de pronto | Onde rodar |
|---|---|---|---|
| T11 | **Consolidar as linhas paralelas** (PRs #29 a #41 e o ramo `work/kn-lr-schedule-20261219`) numa linha só, com ordem de merge | Um único ramo com KN-004 + teacher forcing + agenda de taxa + correções, e a `main` recebendo-o por um PR revisado | GitHub |
| T2 | Zerar os erros de compilação que o CI já mostra (duplicatas do KN-004, `BotRuntimeService`, `KellvynRuntime`, `KellvynVectorStudio`, `KellvynAgentLabTraceStore` etc.) e resolver a divergência do hash de `MainActivity.java` na trava de interface | `testDebugUnitTest assembleDebug` verdes | CI |
| T3 | Validar no CI o **teacher forcing do PR #35** (testes de equivalência de perda e de gradiente multi-token) | Testes do PR #35 verdes; perda de uma passada == média por token | CI |
| T3b | **Agenda de taxa (aquecimento + cosseno)** no treino: implementada em `work/kn-lr-schedule-20261219` (pipeline + `seedCorpusProfile()` + `KellvynLearningRateScheduleTest`). Falta compilar e medir | Testes verdes; no corpus semente, ≥60% de acerto exato em TEST com o perfil de 6 épocas, dentro de 100 mil tokens-alvo | CI + Kotlin |
| T4 | **Persistir a aprovação comportamental** (hoje `behaviorApprovedFingerprint` só vive em memória e os TEST não são gravados) | Depois de reiniciar o app, o chat continua liberado para o mesmo checkpoint | Ambiente com Kotlin |
| T5 | Importar `tools/kn-lab/corpus/kn_seed_pt_v1.jsonl` pelo menu "+" e treinar com o perfil do corpus semente até passar nos portões | Checkpoint instalado; os dois portões passam no aparelho | Poco F6 |
| T6 | Corpus de decisões do KELLVYN/1 (responder, chamar ferramenta, planejar) | Corpus no contrato JSONL passa no leitor; benchmark de decisões ≥ meta | Termux + app |
| T7 | Auditar `Specialist*`, `AgentLab*`, `AgentCreation*` (~210 KB) **e os PRs #40 e #41 (executor externo "Capy")** contra a regra "uma única IA, sem agentes de terceiros" | Decisão registrada: manter isolado, renomear, remover ou rejeitar | Leitura de código |
| T8 | Varredura de segredos no repositório público | Nenhum token no histórico; tokens expostos revogados | GitHub (Settings, Code security) |
| T9 | Ampliar variedade do corpus (frases-base novas) e medir `generalization_check.py` | Acerto em frases nunca vistas sobe de 2,9% para ≥30% | Termux |
| T10 | Medir no Poco F6: memória, passos/s, temperatura, bateria | Tabela de medições anexada ao brief | Poco F6 |
| T12 | Benchmark de cópia de fato do contexto (PR #38 deu 0 de 20): variar a posição do fato e investigar mecanismo de cópia | ≥50% em fatos inéditos | Ambiente com Kotlin |
