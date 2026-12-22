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

## Particionamento sem vazamento de paráfrases

- O gerador v2 preserva o contrato JSONL de sete campos e codifica a família de frase no `id`: `kn004v2_<intenção>_<frase>_<variação>`.
- Prefixos e sufixos da mesma frase-base são sempre atribuídos à mesma partição; nenhuma variação da família aparece simultaneamente em TRAIN e TEST.
- A política v3 deriva o hash da família com o salt fixo `64`, escolhido para equilibrar as 199 famílias em 159 TRAIN / 20 VALIDATION / 20 TEST no corpus v2; não usa textos de resposta nem resultados do modelo para separar. O modelo mantém seed de pesos `7`; o simulador Python usa o mesmo salt de partição `64`.
- IDs sem esse formato continuam aceitos e usam o hash do prompt normalizado, para compatibilidade com corpora externos.

## Limites importantes

- Os simuladores NumPy são auxiliares de investigação, não substitutos do treinamento Kotlin.
- Um resultado PASSA no simulador não aprova checkpoint Android.
- O checkpoint só pode ser promovido depois do gate numérico, do benchmark comportamental TEST e da confirmação do fingerprint dos mesmos pesos.
- Dados de teste nunca podem atualizar pesos.
- O corpus deve conter conteúdo autorizado, original ou licenciado, com proveniência auditável.
- Não coloque segredos, tokens, dados pessoais ou conversas privadas no corpus.
- Esta pasta não cria agentes, provedores, modelos externos ou qualquer dependência para o cérebro central.
