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

## Estado (atualizado com os PRs abertos em dezembro)
- **Há várias linhas paralelas de trabalho** (PRs #29 a #41), todas em rascunho, nenhuma mesclada na `main`.
  A `main` continua com adaptador inerte. É preciso **consolidar numa linha só** (T11).
- O CI **volta a executar** (já aparecem erros reais de compilação: definições duplicadas do KN-004, erros em
  `BotRuntimeService`, `KellvynRuntime`, `KellvynVectorStudio` etc., e divergência do hash de `MainActivity.java`
  na trava de interface). Ver PRs #37 e #39.
- **Teacher forcing em Kotlin já existe no PR #35** (um passo por exemplo, épocas embaralhadas, cache do RoPE,
  teste de equivalência e de gradiente). Falta validar no CI.
- Resultados reais de treino em Kotlin (PR #38): intenções com 32 a 80 exemplos de treino chegam a 40% a 60% de
  acerto exato e **reprovam o portão**; cópia de fato inédito do contexto: **0 de 20**.
- **Não existe checkpoint aprovado.** Sem ele, o chat não responde.

## Números que importam
- Modelo padrão: V=321, d=32, FFN 64, 2 camadas, 4 cabeças, contexto 256 → **41.601 parâmetros**.
- Tetos da linha PR #31: ~11 M parâmetros, 500 KB de corpus, 1.000 exemplos, **100 mil passos contados em tokens-alvo**.
- Partição por hash do prompt (semente 20261120): 80% treino, 10% validação, 10% teste.
- Portão comportamental: ≥20 exemplos TEST, acerto exato ≥60%, F1 ≥0,80 (texto normalizado).

## O que a bancada (`tools/kn-lab/`) mostrou, com o corpus semente de 603 exemplos de treino
| Receita de treino | Épocas | Acerto exato (TEST) |
|---|---|---|
| Treino antigo (um passo por token) | 1 | 0% |
| Teacher forcing, **um passo por exemplo**, taxa constante (como o PR #35) | 3 / 5 / 20 | 4,9% / 13,4% / **39%** |
| Teacher forcing, **lote 8 + aquecimento e queda da taxa** | 20 / 30 | **95,1%** / 95,1% |

Conclusões: (1) o lote e a agenda de taxa importam tanto quanto o teacher forcing; (2) o orçamento de 100 mil
"passos" conta tokens-alvo, então só cabem ~5 épocas (20.627 tokens por época) e o treino **não passa**; o orçamento
precisa contar passos do otimizador ou subir para ≥ 420 mil.

Mas só **2,9%** em frases-base nunca vistas (7,3% com 140 mil parâmetros): o modelo **decora intenções**, não entende
português. O gargalo é a variedade dos dados.

## Próximos passos (ver `TASKS.md`)
1. Consolidar as linhas paralelas. 2. Zerar os erros de compilação no CI. 3. Lote + agenda de taxa + orçamento de
passos no treino Kotlin. 4. Persistir a aprovação comportamental. 5. Importar o corpus semente e passar nos portões.
