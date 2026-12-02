# KN-004 — registro de desenvolvimento cognitivo
**Data:** 02/12/2026  
**Branch:** `experiment/kn-cognition-growth-20261202`  
**PR:** #38 (draft, não mesclada)  
**Escopo:** treino experimental e avaliação de generalização do Transformer próprio KN-004. Nenhuma mudança em `main`, interface ou APK.

## Arquitetura preservada

A inspeção do histórico do repositório encontrou, na branch experimental de recuperação, código anterior do trabalho Android Studio:
- `KellvynCognitiveKernel`: um único loop central de decisão; delegação desativada.
- `KellvynMemory` e `KellvynEncryptedMemoryRepository`: recuperação lexical e armazenamento local autenticado/criptografado, com regras de proveniência e aprovação.
- `KellvynTaskPlanner`: validação de dependências, risco, pré-condições, aprovação do proprietário e evidência independente.
- `KellvynDecisionProtocol`: contrato estruturado KELLVYN/1 para respostas, chamadas de ferramenta e planos.
- Adaptador de inferência KN-004 e registro de ferramentas determinísticas.

Esses módulos são código experimental preservado; não significam que a inteligência já esteja ativa no APK. A integração permanece separada do núcleo neural isolado e ainda precisa de build/testes completos.

## Modelo e método

O núcleo é um Transformer decoder-only KN-004 nativo em Kotlin, com tokenizer BPE, treino teacher-forced sobre completions, gradientes pela sequência e pelos blocos, checkpoint próprio e embaralhamento determinístico dos exemplos em cada época.

As experiências usam dados sintéticos escritos para este teste, com proveniência `owner-created`. Os exemplos são separados em TRAIN, VALIDATION e TEST; o conjunto TEST não participa dos gradientes. Cada rodada cria pesos temporários do zero, salva/carrega um checkpoint temporário, executa os gates e registra todas as respostas geradas. Nenhum checkpoint experimental é instalado como modelo de produção.

## Experimento 1

**Run:** [46805977991](https://github.com/ar2233789-oss/kellvyn-ai-assistant/actions/runs/46805977991)  
**Configuração:** embedding 16, 2 cabeças, FF 32, profundidade 2; 32 TRAIN / 8 VALIDATION / 20 TEST; 103.680 passos.

| Medida | Resultado |
|---|---:|
| Loss VALIDATION inicial → final | 5,9484 → 0,0672 |
| Loss TEST reservado | 0,3661 |
| Exact match em TEST | 8/20 = 40% |
| F1 médio de tokens | 45,2% |
| Gate numérico | aprovado |
| Gate comportamental | reprovado |

Por intenção: identidade 4/5; capacidades 0/5; memória 1/5; integração 3/5. Houve confusão entre as quatro respostas.

## Experimento 2

**Run:** [46806268938](https://github.com/ar2233789-oss/kellvyn-ai-assistant/actions/runs/46806268938)  
**Configuração:** embedding 32, 4 cabeças, FF 64, profundidade 2; 64 TRAIN / 12 VALIDATION / 20 TEST; 193.920 passos.

| Medida | Resultado |
|---|---:|
| Loss VALIDATION inicial → final | 5,9709 → 0,1629 |
| Loss TEST reservado | 0,1702 |
| Exact match em TEST | 12/20 = 60% |
| F1 médio de tokens | 65,8% |
| Gate numérico | aprovado |
| Gate comportamental | reprovado |

Por intenção: identidade 5/5; capacidades 1/5; memória 2/5; integração 4/5. A exatidão subiu 20 pontos percentuais e a perda de TEST caiu de 0,3661 para 0,1702. Mesmo assim, o gate comportamental corretamente recusou a integração porque o F1 ficou abaixo do mínimo de 80%.

## Experimento 3 — em execução

**Commit:** `6d66b122bdbc2cae1975090cd1cd3d40b5e9ed31`  
**Run:** [46806744143](https://github.com/ar2233789-oss/kellvyn-ai-assistant/actions/runs/46806744143)  
**Configuração:** mesma dimensão do experimento 2; 80 TRAIN / 16 VALIDATION / 20 TEST; 160 épocas. Foram ampliadas as classes de capacidade e memória e encurtadas as respostas-alvo para tornar as intenções mais distinguíveis. Resultado ainda NÃO disponível neste registro.

## Interpretação técnica

1. O Transformer já aprende associações distintas em uma escala experimental; a execução e a geração local foram comprovadas.
2. A generalização permanece desigual: identidade e integração são muito melhores que capacidade e memória.
3. Loss baixa, aprovação numérica ou saída não vazia não provam raciocínio geral. O gate comportamental precisa passar separadamente.
4. O tamanho e a diversidade destes corpora sintéticos são insuficientes para um assistente generalista em português.
5. Os testes atuais não validam execução no Poco F6 e não provam conexão ao chat principal.

## Próximos passos

1. Ler o resultado do experimento 3 e comparar as quatro classes, não só a métrica global.
2. Construir um teste de memória *in-context*: fornecer fatos em turnos anteriores e perguntar por valores inéditos, medindo recuperação sem vazamento entre TRAIN/TEST.
3. Preparar uma bateria separada para o contrato KELLVYN/1 — FINAL, CALL_TOOL e PLAN — porque a arquitetura recuperada exige saídas estruturadas para o cérebro usar ferramentas.
4. Só usar corpus maior depois de auditar licença, proveniência, privacidade e limites de recursos.
5. Manter o gate comportamental, a revisão de integração e a validação no aparelho. Não instalar nem substituir pesos com base nestes testes.

**Estado:** pesquisa experimental; nenhum merge, alteração na `main`, APK de produção ou teste físico do Poco F6 foi realizado por este trabalho.
