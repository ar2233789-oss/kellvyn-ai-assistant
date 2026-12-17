# BRAIN_BRIEF: o KN em uma página

Leia **este arquivo primeiro**. Os documentos longos de status são arquivo morto. Atualize este brief ao fechar cada tarefa.

## O que é
KN (Kellvyn Neural): cérebro nativo em Kotlin, feito do zero, sem pesos nem serviços de terceiros. Linha atual: **KN-004**
(Transformer multi-bloco, BPE próprio, treino próprio). Código em `android/app/src/main/java/com/kellvyn/assistant/neural/`.

## Invariantes (não mudar sem decisão registrada em `DECISIONS.md`)
1. Nenhum peso, modelo ou serviço de terceiros como cérebro.
2. Todo exemplo de treino tem proveniência (7 campos JSONL) e passa pelo filtro de dados sensíveis.
3. O chat só responde depois dos **dois portões**: numérico e comportamental.
4. Uma única IA (Kellvyn IA). Rede só com permissão do proprietário. Nada é dito como "feito" sem evidência.

## Estado (medido por leitura de código; nada foi executado)
- Código escrito ~53% · verificado ~3% · **índice 28%** (régua em `docs/kellvyn/KN_CAPABILITY_AUDIT_*`).
- CI do GitHub não executa (`runner_id=0`). `main` está com adaptador inerte. PR #31 (rascunho) restaura o núcleo.
- **Não existe checkpoint treinado.** O app ainda treina **um passo por token** (lento).

## Números que importam
- Modelo padrão: V=321, d=32, FFN 64, 2 camadas, 4 cabeças, contexto 256 → **41.601 parâmetros**.
- Tetos do código: ~11 M parâmetros, 500 KB de corpus, 1.000 exemplos, 100 mil passos.
- Partição por hash do prompt (semente 20261120): 80% treino, 10% validação, 10% teste.
- Portão comportamental: ≥20 exemplos TEST, acerto exato ≥60%, F1 ≥0,80 (texto normalizado).

## O que a bancada (`tools/kn-lab/`) mostrou
- Treino atual (1 passo/token), 1 época: acerto exato **0%**.
- Teacher forcing + lote 8 + 50 épocas, 192 merges: **96,3%** de acerto exato, os dois portões passam.
- Mas só **2,9%** em frases-base nunca vistas: o modelo **decora intenções**, não entende português.

## Próximos passos (ver `TASKS.md`)
1. Fazer o CI rodar. 2. Compilar e testar o PR #31. 3. Teacher forcing em Kotlin.
4. Persistir a aprovação comportamental. 5. Importar o corpus semente e passar nos portões no aparelho.
