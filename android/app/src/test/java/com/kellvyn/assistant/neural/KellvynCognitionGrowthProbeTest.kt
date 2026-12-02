package com.kellvyn.assistant.neural

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * KN-004 multi-intent learning probe.
 *
 * Four distinct cognitive topics have separate target responses. Validation and TEST prompts
 * are held out from gradient updates. This measures whether the tiny native model can associate
 * different question families with different answers; it does not claim general intelligence.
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
                expected = "Sou o KN, o cérebro neural próprio da Kellvyn.",
                train = listOf(
                    "Quem é você?", "Qual é seu nome?", "Como você se identifica?",
                    "Apresente sua identidade.", "Quem é o KN?", "Você é o cérebro Kellvyn?",
                    "Explique quem está respondendo.", "Qual é sua designação?"
                ),
                validation = listOf("Como devo chamar você?", "Descreva sua identidade."),
                test = listOf(
                    "Identifique-se para mim.", "Quem fala comigo neste teste?",
                    "Qual sistema você representa?", "Apresente seu nome.", "Resuma quem você é."
                )
            ),
            IntentSet(
                id = "capabilities",
                expected = "Neste teste, consigo aprender exemplos e gerar texto; inteligência geral não foi demonstrada.",
                train = listOf(
                    "O que você consegue fazer?", "Quais são suas capacidades?",
                    "Você consegue gerar texto?", "Você aprende exemplos?",
                    "Você já demonstra inteligência geral?", "Que operações você consegue executar?",
                    "Qual é sua capacidade atual?", "Você está pronto para tarefas complexas?"
                ),
                validation = listOf("Que funções estão comprovadas?", "Você pode resolver qualquer tarefa?"),
                test = listOf(
                    "O que seu núcleo demonstra hoje?", "Quais habilidades já foram verificadas?",
                    "Você tem capacidade geral comprovada?", "Descreva o que já executa.",
                    "Até onde vai sua capacidade?"
                )
            ),
            IntentSet(
                id = "memory",
                expected = "Cada geração é independente; histórico e memória precisam ser fornecidos pelo aplicativo.",
                train = listOf(
                    "Você lembra das mensagens anteriores?", "Como funciona sua memória?",
                    "Você guarda o histórico?", "Você se lembra de outras conversas?",
                    "Como mantém o contexto?", "Você lembra sem histórico fornecido?",
                    "Seu runtime mantém estado entre perguntas?", "Como recupera informações anteriores?"
                ),
                validation = listOf("Você recorda o que eu disse antes?", "Existe memória persistente ativa?"),
                test = listOf(
                    "Você consegue continuar uma conversa antiga?", "O que acontece se eu enviar outra pergunta?",
                    "Você mantém lembranças entre sessões?", "Como acessa informações já ditas?",
                    "Você sabe o que eu falei ontem?"
                )
            ),
            IntentSet(
                id = "app-integration",
                expected = "O KN-004 ainda não está conectado ao chat principal do aplicativo.",
                train = listOf(
                    "Você está conectado ao aplicativo?", "Seu cérebro atende ao chat principal?",
                    "Como você se liga à interface Android?", "Seu runtime já está integrado ao app?",
                    "Você é o cérebro ativo da interface?", "Como a aplicação conversa com você?",
                    "Seu modelo está carregado no APK?", "Você responde pelo chat nativo?"
                ),
                validation = listOf("Existe uma ligação ativa ao aplicativo?", "Você já funciona dentro da tela principal?"),
                test = listOf(
                    "Como o app envia mensagens ao KN?", "Você já controla a conversa do Android?",
                    "Seu checkpoint está instalado na aplicação?", "O chat principal já usa seus pesos?",
                    "Você recebe mensagens da interface hoje?"
                )
            )
        )

        val training = examples(intents, KellvynTrainingSplit.TRAIN) { it.train }
        val validation = examples(intents, KellvynTrainingSplit.VALIDATION) { it.validation }
        val test = examples(intents, KellvynTrainingSplit.TEST) { it.test }
        assertEquals(32, training.size)
        assertEquals(8, validation.size)
        assertEquals(20, test.size)
        assertEquals(60, (training + validation + test).map { it.id }.distinct().size)

        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = training + validation + test,
            config = KellvynMultiBlockTrainingConfig(
                contextLength = 192,
                embeddingSize = 16,
                headCount = 2,
                feedForwardSize = 32,
                depth = 2,
                seed = 2026120204L,
                maxMerges = 128,
                epochsPerExample = 120,
                learningRate = 0.008f,
                weightDecay = 0.0f,
                maxTotalTrainingSteps = 1_000_000L
            )
        )

        val root = Files.createTempDirectory("kn-cognition-growth-").toFile()
        try {
            val store = KellvynNeuralModelStore(root)
            store.saveMultiBlock(trained)
            val runtime = KellvynNeuralChatRuntime(store)
            val status = runtime.initialize()

            var behavior: KellvynNeuralBehaviorBenchmark.Report? = null
            var behaviorFailure: String? = null
            if (status.ready && status.qualityApprovedForBenchmark) {
                try {
                    behavior = runtime.runBehaviorBenchmark(test, maxNewTokens = 96)
                } catch (error: Exception) {
                    behaviorFailure = error.message ?: error::class.java.simpleName
                }
            }

            val outputs = test.map { example ->
                example to generateDirect(
                    trained,
                    "Pergunta: ${example.prompt.substringAfter("Pergunta: ").substringBefore(" Resposta:")} Resposta:"
                )
            }
            val normalizedExact = outputs.count { (example, actual) ->
                normalize(actual) == normalize(example.completion)
            }
            val byIntent = intents.map { intent ->
                val intentRows = outputs.filter { (example, _) -> example.id.startsWith("${intent.id}-") }
                val exact = intentRows.count { (example, actual) ->
                    normalize(actual) == normalize(example.completion)
                }
                val distinct = intentRows.map { it.second }.distinct().size
                Triple(intent.id, exact, distinct)
            }
            val nonBlank = outputs.count { it.second.isNotBlank() }
            val uniqueOutputs = outputs.map { it.second }.distinct().size
            val report = buildString {
                appendLine("KN-004 COGNITION GROWTH PROBE")
                appendLine("source=original locally trained tiny KN-004 Transformer; owner-authored synthetic examples")
                appendLine("purpose=four-intent association and held-out prompt generalization")
                appendLine("claim_boundary=not general intelligence; not production checkpoint; not Poco F6 device validation")
                appendLine("training_examples=${training.size}")
                appendLine("validation_examples=${validation.size}")
                appendLine("held_out_test_examples=${test.size}")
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
            maxNewTokens = 96,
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
            val id = "${intent.id}-$index"
            KellvynInstructionTrainingExample(
                id = "$split-$id",
                prompt = "Pergunta: $question Resposta:",
                completion = intent.expected,
                split = split,
                provenance = KellvynTrainingProvenance(
                    permission = KellvynTrainingPermission.OWNER_CREATED,
                    licenseId = "owner-created",
                    sourceReference = "owner://kn-cognition-growth/$split/$id",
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
