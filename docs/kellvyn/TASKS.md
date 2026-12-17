# TASKS: fila do KN

Cada tarefa tem **critério de pronto verificável**. Marque como feita só com evidência (saída de teste, hash, medição).

| # | Tarefa | Critério de pronto | Onde rodar |
|---|---|---|---|
| T1 | Fazer o CI rodar (`runner_id=0`) | Workflows terminam com passos e logs, verdes ou vermelhos | Aba Actions do GitHub |
| T2 | Compilar e rodar os testes do PR #31; corrigir o que falhar | `testDebugUnitTest` verde; lista dos erros corrigidos | CI, Codespaces ou sessão de nuvem |
| T3 | **Teacher forcing em Kotlin** no `KellvynMultiBlockTransformer` e no pipeline: uma passada por exemplo, mini-lote, épocas embaralhadas, agenda de taxa, RoPE em tabela, norma final | `checkGradients` verde; teste unitário: perda de uma passada == média das perdas por token; tempo por época ≥10× menor | Ambiente com Kotlin |
| T4 | **Persistir a aprovação comportamental** (hoje `behaviorApprovedFingerprint` só vive em memória e os TEST não são gravados) | Depois de reiniciar o app, o chat continua liberado para o mesmo checkpoint | Ambiente com Kotlin |
| T5 | Importar `tools/kn-lab/corpus/kn_seed_pt_v1.jsonl` pelo menu "+" e treinar até passar nos portões | Checkpoint instalado; os dois portões passam no aparelho | Poco F6 |
| T6 | Corpus de decisões do KELLVYN/1 (responder, chamar ferramenta, planejar) | Corpus no contrato JSONL passa no leitor; benchmark de decisões ≥ meta | Termux + app |
| T7 | Auditar `Specialist*`, `AgentLab*`, `AgentCreation*` (~210 KB) contra a regra "uma única IA" | Decisão registrada: manter isolado, renomear ou remover | Leitura de código |
| T8 | Varredura de segredos no repositório público | Nenhum token no histórico; tokens expostos revogados | GitHub (Settings, Code security) |
| T9 | Ampliar variedade do corpus (frases-base novas) e medir `generalization_check.py` | Acerto em frases nunca vistas sobe de 2,9% para ≥30% | Termux |
| T10 | Medir no Poco F6: memória, passos/s, temperatura, bateria | Tabela de medições anexada ao brief | Poco F6 |
