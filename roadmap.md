# KN-004 — roadmap e evidências

Última conferência: 24/12/2026  
Branch: `work/kn004-core-training-recovery-20261220`  
PR: [#45 — central execution and training recovery](https://github.com/ar2233789-oss/kellvyn-ai-assistant/pull/45)  
HEAD conferido antes deste registro: `eb3c9f5b2008a6a074232d85f0131d60c2564616`.

Este arquivo substitui o checklist antigo, que já não representava o código e os testes existentes. O status separa implementação, validação em CI e validação em aparelho físico.

## Evidências concluídas nesta revisão

- [x] Núcleo de execução central separado do coordenador legado; delegações são desativadas no kernel central e existem testes de continuidade sem especialistas.
- [x] Transformer decoder-only KN-004, tokenizer BPE, backpropagation multi-bloco, AdamW, treinamento teacher-forced em lote e checkpoint versionado com checksum.
- [x] Pipeline Kotlin local com partições TRAIN/VALIDATION/TEST, proveniência, detecção de duplicatas/vazamento, limites de memória/passos e cancelamento.
- [x] Promoção do modelo principal condicionada ao gate numérico, benchmark comportamental TEST e fingerprint idêntico; rejeições preservam o checkpoint anterior.
- [x] Importação explícita de JSONL local com auditoria antes do treinamento. A simulação Python é auxiliar e não substitui o treino Kotlin.
- [x] Build APK do PR #45: workflow [Build APK #689](https://github.com/ar2233789-oss/kellvyn-ai-assistant/actions/runs/51671633579) concluído com sucesso. Artefato `Kellvyn-IA-APK` publicado.
- [x] Emulador Android 15: instalação, inicialização e captura da tela nativa concluídas. Comparação visual do fluxo Poco F6 virtual concluída com sucesso em [workflow #845](https://github.com/ar2233789-oss/kellvyn-ai-assistant/actions/runs/51671633589).
- [x] Verificação NumPy de gradientes/teacher-forcing concluída com sucesso no workflow KN #113.
- [x] Regressões direcionadas de auditoria/controlador JSONL concluídas com sucesso no workflow KN #113.

## Em validação

- [ ] Suíte Kotlin completa, compilação global e teste de ponta a ponta do corpus integral no pipeline Kotlin. O workflow [KN cognitive continuity #113](https://github.com/ar2233789-oss/kellvyn-ai-assistant/actions/runs/51671633620) ainda estava executando a etapa completa de testes na última leitura.
- [ ] Resultados finais dos perfis de treinamento e métricas comportamentais Kotlin no conjunto TEST. Não tratar resultados do simulador NumPy como aprovação do checkpoint Android.
- [ ] Confirmar que o APK e o checkpoint aprovado carregam sem duplicar estados AdamW e sem regressão de memória no aparelho real.

## Bloqueios funcionais conhecidos

- O corpus semente atual contém 48 intenções de pergunta/resposta direta. Ele não treina ainda a seleção de ferramentas, chamadas estruturadas ou propostas de plano.
- `KellvynMultiBlockInferenceEngine` usa apenas a última mensagem do usuário e não incorpora a lista de ferramentas no prompt. A saída estruturada de ferramenta/plano permanece recusada pelo decoder. Isso é uma barreira intencional, não uma capacidade já pronta.
- O emulador Android 15 não substitui um teste de inferência local no Poco F6 físico. Essa validação ainda depende do aparelho.
- O PR permanece em rascunho e não deve ser mesclado enquanto a suíte principal, o benchmark Kotlin e os bloqueios acima não forem resolvidos.

## Próximas tarefas, em ordem

1. Concluir o workflow KN #113; corrigir qualquer falha real na suíte Kotlin e repetir os gates.
2. Registrar e analisar as métricas emitidas pelo teste Kotlin do corpus integral: contagem TRAIN/VALIDATION/TEST, passos, losses, exact match, token F1 e fingerprint.
3. Projetar uma segunda etapa de dados originais para protocolo KELLVYN/1 (FINAL, CALL_TOOL e PLAN), com particionamento independente e benchmark TEST próprio. Só depois habilitar contexto de ferramentas/turnos no adaptador neural.
4. Instalar o APK e validar o carregamento/resposta local no Poco F6 físico, incluindo memória, reinício do processo e persistência do checkpoint.
5. Atualizar a prontidão do PR apenas com as evidências acima; não mesclar antecipadamente.

## Regra de progresso

Percentual só deve ser declarado depois de definir os critérios e comprovar os gates correspondentes. Build do APK, emulador, simulador e testes unitários são evidências distintas; nenhum deles, isoladamente, significa que o cérebro já está pronto para ferramentas, planejamento ou uso diário.
