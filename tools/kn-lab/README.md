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

## Particionamento v3 estratificado sem vazamento de paráfrases

- O gerador v3 preserva o contrato JSONL de sete campos, contém 48 intenções, 243 famílias de frase e 1.200 exemplos originais. O ID codifica intenção, total de famílias, família-base e variação: `kn004v3_<intenção>_<total>_<família>_<variação>`.
- Cada intenção reserva deterministicamente uma família para VALIDATION e uma para TEST; as demais ficam em TRAIN. Assim, as 48 intenções aparecem nos três conjuntos e nenhuma paráfrase de família treinada aparece na avaliação.
- VALIDATION e TEST retêm uma única variante determinística por família; TRAIN mantém todas as variantes. Isso evita inflar avaliação com prefixos/sufixos quase idênticos.
- O salt de partição é `64`; o modelo inicializa pesos com seed `7` e embaralha exemplos com `java.util.Random(11)`. O simulador Python reproduz ordenação, amostragem, `Collections.shuffle` e agenda warmup-cosine do aplicativo.
- IDs v2 e corpora externos sem esse formato continuam compatíveis com a divisão determinística anterior.

## Limites importantes

- Os simuladores NumPy são auxiliares de investigação, não substitutos do treinamento Kotlin.
- Um resultado PASSA no simulador não aprova checkpoint Android.
- O checkpoint só pode ser promovido depois do gate numérico, do benchmark comportamental TEST e da confirmação do fingerprint dos mesmos pesos.
- Dados de teste nunca podem atualizar pesos.
- O corpus deve conter conteúdo autorizado, original ou licenciado, com proveniência auditável.
- Não coloque segredos, tokens, dados pessoais ou conversas privadas no corpus.
- Esta pasta não cria agentes, provedores, modelos externos ou qualquer dependência para o cérebro central.
