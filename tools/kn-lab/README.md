# KN-004 — laboratório de treinamento

Esta pasta contém experimentos reprodutíveis para preparar e avaliar o pipeline de treinamento do KN-004.

## Sequência

1. Gere um corpus original e versionado:
   `python3 tools/kn-lab/gen_corpus.py corpus/kn_seed_pt_v1.jsonl`
2. Verifique a matemática do treino token-a-token:
   `python3 tools/kn-lab/sim_kn004.py --check`
3. Verifique gradientes e equivalência do teacher forcing:
   `python3 tools/kn-lab/sim_tf.py --check`
4. Execute simulações pequenas antes de dimensionar:
   `python3 tools/kn-lab/sim_kn004.py --corpus corpus/kn_seed_pt_v1.jsonl`
   `python3 tools/kn-lab/sim_tf.py --corpus corpus/kn_seed_pt_v1.jsonl`
5. Só depois reproduza a configuração aprovada no Kotlin e execute os gates do aplicativo.

## Particionamento v4 estratificado sem vazamento de paráfrases

- O gerador v4 mantém o contrato JSONL de sete campos e cria 48 intenções, 480 famílias originais e 2.400 exemplos. Cada ID codifica intenção, número de famílias, família-base e variante: `kn004v4_<intenção>_<total>_<família>_<variação>`.
- Por intenção, duas famílias inteiras ficam em TEST, uma em VALIDATION e sete em TRAIN. Todas as cinco variações da família VALIDATION e as dez variações das duas famílias TEST são retidas; isso produz 240 perguntas VALIDATION e 480 perguntas TEST, cinco e dez por intenção, respectivamente.
- As variações de uma família nunca atravessam partições. As 48 intenções são representadas nos três conjuntos, e os dados de avaliação não atualizam pesos nem tokenizer.
- O salt de partição é `64`; o hash da família usa separadores NUL reais entre salt, intenção e índice (`SHA-256("64\\0<intenção>\\0<família>")`). A política Kotlin v8 retém todas as variações das famílias reservadas. A política v6 corrigiu a versão anterior, que usava a sequência literal `\\u0000` e, por isso, escolhia famílias diferentes das usadas no simulador. A inicialização neural usa a mesma sequência de `java.util.Random(7)` e o mesmo arredondamento Float32 do Kotlin. O embaralhamento usa `java.util.Random(11)`. O Transformer aplica scheduled sampling a partir de 25% das épocas, com rampa até 15% de prefixos gerados pelo próprio modelo; os alvos continuam sendo os tokens corretos. O simulador TF espelha essa agenda. O simulador reproduz a seleção Kotlin (quotas 60/15/25, limite de 2.000 exemplos, 500.000 bytes, orçamento de passos e BPE por `epochs`/`merges`), além de `Collections.shuffle`, warmup-cosine e penalidade de repetição. As atualizações NumPy continuam em precisão dupla; métricas do simulador continuam aproximadas e não substituem o benchmark Kotlin/Android.
- IDs v2 e v3 e corpora externos continuam compatíveis com suas políticas anteriores.
 
## Limites importantes

- Os simuladores NumPy são auxiliares de investigação, não substitutos do treinamento Kotlin.
- Um resultado PASSA no simulador não aprova checkpoint Android.
- O checkpoint só pode ser promovido depois do gate numérico, do benchmark comportamental TEST e da confirmação do fingerprint dos mesmos pesos.
- Dados de teste nunca podem atualizar pesos.
- O corpus deve conter conteúdo autorizado, original ou licenciado, com proveniência auditável.
- Não coloque segredos, tokens, dados pessoais ou conversas privadas no corpus.
- Esta pasta não cria agentes, provedores, modelos externos ou qualquer dependência para o cérebro central.


## Corpus experimental de protocolo KELLVYN/1

- `gen_protocol_corpus.py` gera separadamente 480 exemplos sintéticos: 48 intenções, com 160 saídas `FINAL`, 160 `CALL_TOOL` e 160 `PLAN`.
- O catálogo limita as chamadas a cinco ferramentas locais `READ_ONLY`: busca de símbolos, busca de referências, contorno de arquivo e consultas de fila/tarefa. Os argumentos respeitam os nomes e formatos dos contratos do registro de ferramentas.
- Os planos usam apenas etapas de leitura, dependências explícitas, pré-condições e critérios verificáveis. Nenhum exemplo `DELEGATE` é gerado.
- Os IDs mantêm o formato de famílias v4; as dez paráfrases de cada intenção permanecem na mesma família lógica para o particionamento do leitor Kotlin.
- CI valida determinismo/JSONL/hex no Python e passa os exemplos pelo leitor JSONL, parser KELLVYN/1, schemas de ferramentas e planner Kotlin.
- **Não está ligado ao runtime nem liberado para o treinamento ativo.** O adapter atual continua sendo pergunta/resposta de uma mensagem e não inclui catálogo de capacidades no prompt. A ativação exige adapter protocol-aware, seleção de ferramentas contextual, benchmark TEST independente e gate de promoção com fingerprint.
- O corpus é uma base de contrato e não uma prova de competência do modelo. Mesmo que o parser aceite os registros, só um treinamento Kotlin real e um benchmark comportamental aprovado podem qualificar os pesos.


## Ajuste de decodificação para tokens BPE repetidos

- A validação Kotlin do corpus seed mediu loss de validação 0,268, mas apenas 25% de exact match e F1 0,312 ao usar penalidade cumulativa de repetição de 0,12 em cada token gerado.
- O tokenizer KN-004 é byte-level BPE. Letras, espaços e fragmentos de byte repetem legitimamente em texto natural; uma penalidade cumulativa global altera o argmax e pode corromper a sequência mesmo quando a loss teacher-forced está baixa.
- O default de `KellvynMultiBlockInferenceEngine.Config` e `KellvynSamplingConfig` passa a ser `repetitionPenalty = 0.0`. A penalidade permanece configurável para experiências posteriores e seus testes explícitos continuam ativos.
- A validação comportamental integral permanece exigida em TEST. Não reduzir thresholds nem promover checkpoint com base apenas em loss.


## Treinar o KN-004 conjunto no aparelho

O workflow **KN-004 joint Q&A + KELLVYN protocol training diagnostic** publica o artefato
`kn004-joint-corpus-v8`, contendo `kn_joint_seed_v8.jsonl` e seu SHA-256.

1. Baixe o artefato `kn004-joint-corpus-v8` na execução mais recente concluída do workflow.
2. Extraia `kn_joint_seed_v8.jsonl` no telefone.
3. No chat da Kellvyn, anexe esse arquivo e envie: **Treinar cérebro local KN-004 protocolo**.
4. O Android fará a auditoria JSONL, treinamento local, checkpoint candidato e os dois gates de TEST.
5. O protocolo disponibiliza oito ferramentas locais somente de leitura (navegação de código, descoberta/listagem de projetos, leitura limitada do workspace e estado da fila); o checkpoint só substitui o anterior se passar pelo gate geral e pelo gate KELLVYN/1 (FINAL, CALL_TOOL e PLAN), incluindo cobertura por ferramenta.

O artefato contém apenas dados de treinamento originais. Ele não é um modelo pré-treinado e não executa inferência remota. Depois de importado, o treinamento e a inferência usam o próprio aparelho.
