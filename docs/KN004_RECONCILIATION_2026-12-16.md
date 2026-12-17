# KN-004 — reconciliação e correções iniciais (16/12/2026)

## Base preservada

Esta linha de trabalho parte de `experiment/kn-cognitive-continuity-20261202` e preserva `main`, a branch de integração de novembro e as branches de laboratório existentes.

Foram trazidas de `kn-lab-corpus` somente as três ferramentas de laboratório:
- `tools/kn-lab/gen_corpus.py`
- `tools/kn-lab/sim_kn004.py`
- `tools/kn-lab/sim_tf.py`

Os três arquivos são simulações e utilitários experimentais; não substituem o pipeline Kotlin nem são dependência do runtime.

## Erros confirmados no CI de 02/12

O workflow `KN cognitive continuity tests` chegou a `:app:compileDebugKotlin` e falhou com:
- duplicação de `KellvynMultiBlockTrainingQualityGate` entre o pipeline e seu arquivo próprio;
- duplicação de `KellvynSamplingConfig` e `KellvynTokenSampler` entre `KellvynNeuralChatRuntime.kt` e `KellvynTokenSampler.kt`;
- uso de `taskStatusProvider` fora do escopo em `KellvynAutomationTools`;
- diretórios nullable passados a funções que exigem `File`;
- chamada incorreta de `KellvynMemoryTools.create`;
- método de reset exposto no runtime, mas não no adaptador `LocalBrain`;
- uso de `CoroutineScope.cancel` sem importar a extensão;
- import ausente do gate de treinamento Transformer usado pelo runtime;
- retorno ausente no harness de avaliação.

## Correções aplicadas nesta branch

Este primeiro lote:
- remove declarações duplicadas mantendo as implementações centralizadas;
- corrige os parâmetros e a nulabilidade descritos acima;
- importa o gate Transformer já existente;
- amplia o workflow para compilar todos os fontes Kotlin, executar testes unitários e montar o APK nesta branch;
- integra os três scripts do laboratório e documenta os limites entre simulação e treinamento real.

## Próxima sequência obrigatória

1. Fazer o CI desta branch passar e corrigir todos os erros novos revelados.
2. Unificar a promoção do checkpoint: gate numérico + benchmark TEST + fingerprint no mesmo caminho de instalação.
3. Expor a auditoria e o treinamento JSONL ao laboratório/app por uma API segura, sem colocar esses controles no núcleo cognitivo.
4. Testar o checkpoint no runtime central e provar a resposta pelo chat principal.
5. Só então revisar integração e promoção para a branch de integração. `main` não deve receber o KN até haver APK e testes aprovados.
