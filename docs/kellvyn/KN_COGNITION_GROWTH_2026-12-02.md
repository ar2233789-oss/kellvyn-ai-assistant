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

## Experimento 3 — concluído

**Commit:** `6d66b122bdbc2cae1975090cd1cd3d40b5e9ed31`  
**Run:** [46806744143](https://github.com/ar2233789-oss/kellvyn-ai-assistant/actions/runs/46806744143)  
**Configuração:** embedding 32, 4 cabeças, FF 64, profundidade 2; 80 TRAIN / 16 VALIDATION / 20 TEST; 160 épocas. As classes de capacidades e memória receberam mais exemplos e respostas-alvo mais curtas.

| Medida | Resultado |
|---|---:|
| Loss VALIDATION inicial → final | 6,0335 → 0,5776 |
| Loss TEST reservado | 0,8453 |
| Exact match em TEST | 9/20 = 45% |
| F1 médio de tokens | 45% |
| Gate numérico | aprovado |
| Gate comportamental | reprovado |

Por intenção: identidade 2/5; capacidades 4/5; memória 1/5; integração 2/5. A classe de capacidades melhorou, mas identidade e integração regrediram em relação à iteração 2. Uma geração direta truncou uma sequência UTF-8 e exibiu `U+FFFD`; o runtime normal rejeita esse tipo de resposta, mas o relatório direto não separou contagem de texto válido de texto apenas não vazio. Isso precisa ser corrigido nos próximos probes.

## Experimento 4 — recuperação de fatos inéditos no contexto

**Run:** [46807065993](https://github.com/ar2233789-oss/kellvyn-ai-assistant/actions/runs/46807065993)  
**Artefato:** `kn-004-in-context-recall-report`  
**Configuração:** embedding 32, 4 cabeças, FF 64, profundidade 2; 60 TRAIN / 10 VALIDATION / 20 TEST; 101.640 passos. O modelo recebeu um histórico com dois fatos e deveria responder a uma pergunta sobre um valor não visto como completion no treino.

| Medida | Resultado |
|---|---:|
| Loss VALIDATION inicial → final | 6,0070 → 11,3964 |
| Loss TEST reservado | 10,9395 |
| Exact match em TEST | 0/20 = 0% |
| Gate numérico | reprovado |
| Gate comportamental | não executado |

Acerto por tipo: projeto 0/4; gato 0/4; cor 0/4; cidade 0/4; linguagem 0/4. As respostas inventaram valores ou recuperaram valores frequentes do treino. A perda de validação subiu, em vez de cair. O fato solicitado estava sempre na primeira posição do histórico, portanto o teste era favorável ao modelo; mesmo assim, não houve recuperação correta.

Limitação do próprio benchmark: ele mantinha o fato-alvo sempre primeiro. A próxima versão precisa alternar a ordem dos fatos e colocar o alvo em posições diferentes para excluir uma heurística posicional.

## Auditoria da arquitetura cognitiva recuperada

- **Contexto de curto prazo:** `KellvynConversationContext` guarda até 4 turnos e 6.000 caracteres em memória RAM. O ramo de continuidade passa os turnos anteriores ao `KellvynCognitiveKernel`, que os reenvia como mensagens USER/ASSISTANT com confiança rebaixada. É estado temporário, não memória persistente.
- **Restauração da conversa:** a tela guarda o transcript, mas a implementação analisada não demonstra uma rotina que reidrate automaticamente esse transcript em `KellvynConversationContext` após a morte do processo. O comentário de que a tela pode reidratar precisa ser comprovado por teste de ciclo de vida.
- **Memória duradoura:** `KellvynMemory` e o repositório criptografado permitem guardar, pesquisar e apagar registros com proveniência, privacidade e aprovação. O ranker atual é lexical (sobreposição de termos, confiança, recência e bônus de título/tags), não busca vetorial semântica.
- **Memória exposta ao modelo:** `KellvynMemoryTools` registra apenas `memory_search`, explicitamente somente leitura. A API `remember` existe, mas exige origem USER_EXPLICIT ou TOOL_VERIFIED e aprovação do proprietário. Não foi encontrada uma ferramenta de gravação controlada pelo modelo nem escrita automática no loop principal. Portanto, “memória duradoura ativa” não deve ser presumida.
- **Decisão estruturada:** `KellvynDecisionProtocol` valida envelopes KELLVYN/1 (`FINAL`, `CALL_TOOL`, `PLAN`, além do legado `DELEGATE`). O parser é código, não habilidade aprendida. Ainda falta benchmark que mostre o modelo gerando envelopes válidos e escolhendo as ações certas; a política central desativa delegação.

## Interpretação técnica atualizada

1. O KN-004 executa treino e geração de texto; ainda não demonstrou recuperação confiável de valores novos apresentados no contexto.
2. As experiências de intenção são classificadores gerativos minúsculos, com uma frase-alvo por classe. São testes preliminares de associação, não aprendizado geral de linguagem ou raciocínio.
3. O treino de contexto revelou que o modelo atual memoriza padrões e valores do corpus, mas não copia de modo confiável dados inéditos do prompt. Um mecanismo de cópia/ponteiro contextual ou um objetivo de treino específico deve ser pesquisado antes de ampliar o corpus cegamente.
4. A memória de aplicação tem três camadas separadas: histórico curto, busca de memória persistente e capacidade neural de recuperar/copyar fatos. Só as duas primeiras têm código estrutural; a terceira falhou no teste.
5. O protocolo KELLVYN/1 também precisa de benchmark de comportamento. Parser bem testado não significa modelo capaz de usá-lo.
6. Nenhum resultado atual comprova inteligência geral, execução no Poco F6 ou integração de produção.

## Próximos passos

1. Refazer a bateria de recuperação com ordem dos fatos balanceada (alvo em posições diferentes), distratores múltiplos e métrica de UTF-8 válido; congelar o conjunto de perguntas antes de treinar.
2. Pesquisar e prototipar um mecanismo neural de cópia/ponteiro sobre tokens do contexto, com testes de gradiente, comparações contra baseline e limites de recursos.
3. Separar treino de conhecimento geral, raciocínio multi-etapas, cópia factual contextual e geração do protocolo KELLVYN/1; não misturar esses objetivos num benchmark único.
4. Definir um fluxo explícito e auditável para salvar/aprovar memórias duradouras, mantendo busca e escrita com permissões diferentes.
5. Testar reidratação de histórico após reinício de processo.
6. Manter os gates, validar no aparelho e não instalar pesos experimentais como produção.

**Estado:** pesquisa experimental; nenhum merge, alteração na `main`, APK de produção ou teste físico do Poco F6 foi realizado por este trabalho.
