package com.kellvyn.assistant.neural

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * KN-004 cognition growth probe, iteration 3.
 * Capability and memory classes receive more discriminative examples and shorter target answers.
 * All held-out TEST prompts remain excluded from gradient updates.
 */
class KellvynCognitionGrowthProbeTest {
    private data class IntentSet(
        val id: String,
        val expected: String,
        val train: List<String>,
        val validation: List<String>,
        val test: List<String>
    )

    @Test
    fun learnsFourDistinctIntentFamiliesAndReportsHeldOutGeneration() {
        val intents = listOf(
            IntentSet(
                id = "identity",
                expected = "Sou o KN, o cérebro neural da Kellvyn.",
                train = listOf(
                    "Quem é você?", "Qual é seu nome?", "Como você se identifica?",
                    "Apresente sua identidade.", "Quem é o KN?", "Você é o cérebro Kellvyn?",
                    "Explique quem está respondendo.", "Qual é sua designação?",
                    "Qual é sua identidade de sistema?", "Como se chama seu cérebro?",
                    "Quem é o assistente KN?", "Qual é a IA da Kellvyn?",
                    "Qual é a sua natureza?", "Você é o KN-004?",
                    "O que quer dizer Kellvyn Neural?", "Qual nome identifica você?"
                ),
                validation = listOf(
                    "Como devo chamar você?", "Descreva sua identidade.",
                    "Diga quem você é para o usuário.", "Como se chama a IA do projeto?"
                ),
                test = listOf(
                    "Identifique-se para mim.", "Quem fala comigo neste teste?",
                    "Qual sistema você representa?", "Apresente seu nome.", "Resuma quem você é."
                )
            ),
            IntentSet(
                id = "capabilities",
                expected = "Neste protótipo, treino e gero texto.",
                train = listOf(
                    "O que você consegue fazer?", "Quais são suas capacidades?",
                    "Você consegue gerar texto?", "Você aprende exemplos?",
                    "Você já demonstra inteligência geral?", "Que operações você consegue executar?",
                    "Qual é sua capacidade atual?", "Você está pronto para tarefas complexas?",
                    "Quais capacidades o KN demonstra?", "O que seu núcleo consegue fazer?",
                    "Quais habilidades já foram verificadas?", "O que você já sabe fazer?",
                    "O que foi demonstrado no teste?", "Você possui inteligência geral?",
                    "Qual é o alcance das suas funções?", "Que tarefas seu modelo realiza?",
                    "Qual saída o seu modelo já consegue produzir?", "Você sabe escrever uma resposta?",
                    "Seu núcleo consegue treinar e responder?", "Quais operações foram testadas?",
                    "Você executa tarefas ou apenas gera texto?", "O que está funcionando agora?",
                    "Você consegue produzir texto por conta própria?",
                    "Quais resultados o protótipo já alcançou?"
                ),
                validation = listOf(
                    "Que funções estão comprovadas?", "Você pode resolver qualquer tarefa?",
                    "Quais habilidades existem neste protótipo?",
                    "O que seu modelo faz na prática?"
                ),
                test = listOf(
                    "O que seu núcleo demonstra hoje?", "Você tem capacidade geral comprovada?",
                    "Descreva o que já executa.", "Até onde vai sua capacidade?",
                    "Quais tarefas estão ao seu alcance?"
                )
            ),
            IntentSet(
                id = "memory",
                expected = "Preciso que o aplicativo envie o histórico da conversa.",
                train = listOf(
                    "Você lembra das mensagens anteriores?", "Como funciona sua memória?",
                    "Você guarda o histórico?", "Você se lembra de outras conversas?",
                    "Como mantém o contexto?", "Você lembra sem histórico fornecido?",
                    "Seu runtime mantém estado entre perguntas?", "Como recupera informações anteriores?",
                    "Como você recorda mensagens anteriores?", "Há memória entre perguntas?",
                    "Você armazena conversas anteriores?", "O que fica guardado quando conversamos?",
                    "Você mantém contexto de uma sessão?", "O histórico fica com o aplicativo?",
                    "Você se recorda de informações passadas?", "A memória persiste quando o app fecha?",
                    "Você usa as mensagens anteriores como contexto?", "Quem fornece o histórico para você?",
                    "Você consegue lembrar sem receber o histórico?",
                    "O aplicativo precisa enviar mensagens anteriores?",
                    "Como você recupera fatos de uma conversa?", "Você guarda informações entre sessões?",
                    "Você consegue recordar o que foi dito antes?",
                    "Você mantém a conversa sozinho?"
                ),
                validation = listOf(
                    "Você lembra o conteúdo de outros chats?",
                    "Você consegue recordar sem contexto enviado?",
                    "Como o histórico chega ao modelo?",
                    "É possível recuperar a conversa anterior?"
                ),
                test = listOf(
                    "Você consegue continuar uma conversa antiga?",
                    "O que acontece se eu enviar outra pergunta?",
                    "Você mantém lembranças entre sessões?",
                    "Como acessa informações já ditas?",
                    "Você sabe o que eu falei ontem?"
                )
            ),
            IntentSet(
                id = "app-integration",
                expected = "Ainda não estou conectado ao chat principal.",
                train = listOf(
                    "Você está conectado ao aplicativo?", "Seu cérebro atende ao chat principal?",
                    "Como você se liga à interface Android?", "Seu runtime já está integrado ao app?",
                    "Você é o cérebro ativo da interface?", "Como a aplicação conversa com você?",
                    "Seu modelo está carregado no APK?", "Você responde pelo chat nativo?",
                    "Você está ligado ao chat Android?", "O app Kellvyn já usa o KN?",
                    "Qual é a ligação do seu modelo com o aplicativo?",
                    "O cérebro foi ligado à tela principal?",
                    "A interface Android está conectada a você?",
                    "Seu checkpoint está disponível no app?",
                    "O KN já recebe mensagens do aplicativo?",
                    "Você opera dentro da Kellvyn agora?"
                ),
                validation = listOf(
                    "Existe uma ligação ativa ao aplicativo?",
                    "Você já funciona dentro da tela principal?",
                    "O aplicativo já encaminha mensagens ao KN?",
                    "O cérebro já está instalado na interface?"
                ),
                test = listOf(
                    "Como o app envia mensagens ao KN?", "Você já controla a conversa do Android?",
                    "Seu checkpoint está instalado na aplicação?",
                    "O chat principal já usa seus pesos?",
                    "Você recebe mensagens da interface hoje?"
                )
            )
        )

        val training = examples(intents, KellvynTrainingSplit.TRAIN) { it.train }
        val validation = examples(intents, KellvynTrainingSplit.VALIDATION) { it.validation }
        val test = examples(intents, KellvynTrainingSplit.TEST) { it.test }
        assertEquals(80, training.size)
        assertEquals(16, validation.size)
        assertEquals(20, test.size)
        assertEquals(116, (training + validation + test).map { it.id }.distinct().size)

        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = training + validation + test,
            config = KellvynMultiBlockTrainingConfig(
                contextLength = 192,
                embeddingSize = 32,
                headCount = 4,
                feedForwardSize = 64,
                depth = 2,
                seed = 2026120206L,
                maxMerges = 128,
                epochsPerExample = 160,
                learningRate = 0.006f,
                weightDecay = 0.0f,
                maxTotalTrainingSteps = 1_000_000L
            )
        )

        val root = Files.createTempDirectory("kn-cognition-growth-v3-").toFile()
        try {
            val store = KellvynNeuralModelStore(root)
            store.saveMultiBlock(trained)
            val runtime = KellvynNeuralChatRuntime(store)
            val status = runtime.initialize()

            var behavior: KellvynNeuralBehaviorBenchmark.Report? = null
            var behaviorFailure: String? = null
            if (status.ready && status.qualityApprovedForBenchmark) {
                try {
                    behavior = runtime.runBehaviorBenchmark(test, maxNewTokens = 64)
                } catch (error: Exception) {
                    behaviorFailure = error.message ?: error::class.java.simpleName
                }
            }

            val outputs = test.map { example ->
                example to generateDirect(trained, example.prompt)
            }
            val normalizedExact = outputs.count { (example, actual) ->
                normalize(actual) == normalize(example.completion)
            }
            val byIntent = intents.map { intent ->
                val intentRows = outputs.filter { (example, _) ->
                    example.id.startsWith("${intent.id}-")
                }
                val exact = intentRows.count { (example, actual) ->
                    normalize(actual) == normalize(example.completion)
                }
                val distinct = intentRows.map { it.second }.distinct().size
                Triple(intent.id, exact, distinct)
            }
            val nonBlank = outputs.count { it.second.isNotBlank() }
            val uniqueOutputs = outputs.map { it.second }.distinct().size
            val report = buildString {
                appendLine("KN-004 COGNITION GROWTH PROBE V3")
                appendLine("source=original locally trained KN-004 Transformer; owner-authored synthetic examples")
                appendLine("purpose=four-intent association with extra separation for capability and memory queries")
                appendLine("claim_boundary=not general intelligence; not production checkpoint; not Poco F6 device validation")
                appendLine("training_examples=${training.size}")
                appendLine("validation_examples=${validation.size}")
                appendLine("held_out_test_examples=${test.size}")
                appendLine("model=embedding32_heads4_ff64_depth2")
                appendLine("training_steps=${trained.manifest.totalTrainingSteps}")
                appendLine("initial_validation_loss=${trained.manifest.initialValidationLoss}")
                appendLine("final_validation_loss=${trained.manifest.finalValidationLoss}")
                appendLine("held_out_test_loss=${trained.manifest.heldOutTestLoss}")
                appendLine("runtime_ready=${status.ready}")
                appendLine("runtime_detail=${status.detail}")
                appendLine("numeric_gate=${status.qualityApprovedForBenchmark}")
                appendLine("numeric_gate_reasons=${status.qualityReasons.joinToString(" | ")}")
                appendLine("behavior_gate=${behavior?.eligibleForIntegrationReview ?: false}")
                appendLine("behavior_exact_match=${behavior?.exactMatchRate ?: -1.0}")
                appendLine("behavior_token_f1=${behavior?.meanTokenF1 ?: -1.0}")
                appendLine("behavior_reasons=${behavior?.reasons?.joinToString(" | ") ?: "not run"}")
                appendLine("behavior_failure=${behaviorFailure ?: "none"}")
                appendLine("held_out_exact_matches=$normalizedExact/${test.size}")
                appendLine("held_out_exact_rate=${normalizedExact.toDouble() / test.size}")
                appendLine("non_blank_outputs=$nonBlank/${test.size}")
                appendLine("unique_output_strings=$uniqueOutputs/${test.size}")
                byIntent.forEach { (intent, exact, distinct) ->
                    appendLine("intent.$intent.exact=$exact/5")
                    appendLine("intent.$intent.unique_outputs=$distinct/5")
                }
                appendLine("responses_begin")
                outputs.forEach { (example, actual) ->
                    appendLine("intent=${example.id.substringBefore('-')}")
                    appendLine("question=${example.prompt}")
                    appendLine("expected=${example.completion}")
                    appendLine("kn=$actual")
                }
                appendLine("responses_end")
            }
            val workspace = System.getenv("GITHUB_WORKSPACE") ?: "."
            val artifact = File(File(workspace, "out").apply { mkdirs() }, "kn-cognition-growth.txt")
            artifact.writeText(report, Charsets.UTF_8)
            println(report)

            assertEquals("Every held-out question must receive a generated response.", test.size, nonBlank)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun generateDirect(
        trained: KellvynMultiBlockTrainingResult,
        prompt: String
    ): String {
        val prefix = trained.tokenizer.encode(prompt)
        require(prefix.isNotEmpty() && prefix.size <= trained.model.config.contextLength) {
            "Prompt exceeded the KN-004 context window."
        }
        val generated = trained.model.generate(
            prefixTokenIds = prefix,
            maxNewTokens = 64,
            endTokenId = trained.tokenizer.endOfSequenceTokenId
        )
        val continuation = generated.copyOfRange(minOf(prefix.size, generated.size), generated.size)
        return trained.tokenizer.decode(continuation).trim()
    }

    private fun examples(
        intents: List<IntentSet>,
        split: KellvynTrainingSplit,
        questions: (IntentSet) -> List<String>
    ): List<KellvynInstructionTrainingExample> = intents.flatMap { intent ->
        questions(intent).mapIndexed { index, question ->
            val id = "${intent.id}-$index-$split"
            KellvynInstructionTrainingExample(
                id = id,
                prompt = "Pergunta: $question Resposta:",
                completion = intent.expected,
                split = split,
                provenance = KellvynTrainingProvenance(
                    permission = KellvynTrainingPermission.OWNER_CREATED,
                    licenseId = "owner-created",
                    sourceReference = "owner://kn-cognition-growth-v3/$split/${intent.id}-$index",
                    rightsEvidence = "Pergunta e resposta sintéticas originais, escritas para avaliar associação de quatro intenções no KN-004."
                )
            )
        }
    }

    private fun normalize(value: String): String = value.lowercase()
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")
}
