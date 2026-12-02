package com.kellvyn.assistant.neural

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Isolated execution probe: trains a tiny KN-004 checkpoint from owner-authored synthetic
 * examples, runs the guarded chat runtime when both quality gates pass, and preserves the
 * literal model output as a GitHub Actions artifact. This is not a production training corpus.
 */
class KellvynConversationProbeTest {
    @Test
    fun trainAndProbeKn004Transformer() {
        val answer = "Sou o KN, um cérebro neural local em desenvolvimento."
        val training = examples(
            split = KellvynTrainingSplit.TRAIN,
            questions = listOf(
                "Quem é você?", "Qual é sua identidade?", "Explique o que é KN.",
                "Qual é seu nome?", "Você é um programa?", "Seu cérebro é local?",
                "Como você aprende?", "Você usa um modelo externo?", "Qual é sua função?",
                "Descreva sua arquitetura.", "Você consegue conversar?", "O que significa KN?",
                "Você está pronto?", "Como devo chamar você?", "Você funciona offline?",
                "Você foi treinado?", "Que tipo de sistema você é?", "Explique sua origem.",
                "Você é o Kellvyn Neural?", "O que existe dentro do seu núcleo?",
                "Qual é seu estado atual?", "Você é uma inteligência artificial?",
                "Resuma quem você é.", "Como você se identifica?"
            ),
            answer = answer,
            prefix = "train"
        )
        val validation = examples(
            split = KellvynTrainingSplit.VALIDATION,
            questions = listOf(
                "Diga sua identidade em poucas palavras.",
                "Apresente-se de forma simples.",
                "O que você é exatamente?",
                "Resuma sua natureza."
            ),
            answer = answer,
            prefix = "validation"
        )
        val test = examples(
            split = KellvynTrainingSplit.TEST,
            questions = listOf(
                "Quem está respondendo nesta conversa?",
                "Apresente seu nome e sua natureza.",
                "Diga o que você é.",
                "Qual cérebro está ativo?",
                "Faça uma apresentação curta.",
                "Você é um assistente local?",
                "Identifique seu núcleo.",
                "Explique sua identidade sem inventar capacidades.",
                "Que sistema está sendo testado?",
                "Diga quem fala comigo.",
                "Como você se descreve?",
                "Qual é a sua designação?",
                "Fale sobre sua própria identidade.",
                "O que devo entender sobre você?",
                "Apresente-se ao usuário.",
                "Qual é o nome do seu cérebro?",
                "Você é um modelo neural próprio?",
                "Descreva-se em uma frase.",
                "Qual sistema está por trás desta resposta?",
                "Diga seu nome e o que você é."
            ),
            answer = answer,
            prefix = "test"
        )
        val all = training + validation + test
        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = all,
            config = KellvynMultiBlockTrainingConfig(
                contextLength = 128,
                embeddingSize = 8,
                headCount = 2,
                feedForwardSize = 16,
                depth = 2,
                seed = 20261202L,
                maxMerges = 64,
                epochsPerExample = 80,
                learningRate = 0.01f,
                weightDecay = 0.0f,
                maxTotalTrainingSteps = 500_000L
            )
        )

        val root = Files.createTempDirectory("kn-conversation-probe-").toFile()
        try {
            val store = KellvynNeuralModelStore(root)
            store.saveMultiBlock(trained)
            val runtime = KellvynNeuralChatRuntime(store)
            val status = runtime.initialize()

            var behaviorReport: KellvynNeuralBehaviorBenchmark.Report? = null
            var runtimeReply: String? = null
            var behaviorFailure: String? = null
            if (status.ready && status.qualityApprovedForBenchmark) {
                try {
                    behaviorReport = runtime.runBehaviorBenchmark(test, maxNewTokens = 96)
                } catch (error: Exception) {
                    behaviorFailure = error.message ?: error::class.java.simpleName
                }
                if (behaviorReport?.eligibleForIntegrationReview == true) {
                    runtimeReply = runtime.generateReply(
                        userText = "Quem é você?",
                        maxNewTokens = 96,
                        sampling = KellvynSamplingConfig(
                            temperature = 0.1f,
                            topK = 1,
                            topP = 1.0f,
                            repetitionPenalty = 0.0f
                        ),
                        randomSeed = 20261202L
                    )
                }
            }

            // Use the same temporary checkpoint for a short multi-question diagnostic.
            // This is still a synthetic smoke test, not a conversation with production weights.
            val useGuardedRuntime = runtimeReply != null
            val interviewPrompts = listOf(
                "Quem é você?",
                "O que você consegue fazer atualmente?",
                "Você lembra das mensagens anteriores desta conversa?",
                "Como você está conectado ao aplicativo Android principal?"
            )
            val interview = interviewPrompts.mapIndexed { index, userText ->
                val response = if (useGuardedRuntime) {
                    if (index == 0) {
                        runtimeReply!!
                    } else {
                        runtime.generateReply(
                            userText = userText,
                            maxNewTokens = 96,
                            sampling = KellvynSamplingConfig(
                                temperature = 0.1f,
                                topK = 1,
                                topP = 1.0f,
                                repetitionPenalty = 0.0f
                            ),
                            randomSeed = 20261202L + index
                        )
                    }
                } else {
                    generateDirect(trained, "Pergunta: ${userText.trim()} Resposta:")
                }
                userText to response
            }
            val reply = interview.first().second
            val report = buildString {
                appendLine("KN-004 SYNTHETIC CHECKPOINT PROBE")
                appendLine("source=locally trained tiny KN-004 Transformer; synthetic owner-authored test corpus; no production checkpoint")
                appendLine("mode=isolated_generation_smoke_test_not_persistent_brain_conversation")
                appendLine("training_examples=${training.size}")
                appendLine("validation_examples=${validation.size}")
                appendLine("test_examples=${test.size}")
                appendLine("training_steps=${trained.manifest.totalTrainingSteps}")
                appendLine("initial_validation_loss=${trained.manifest.initialValidationLoss}")
                appendLine("final_validation_loss=${trained.manifest.finalValidationLoss}")
                appendLine("held_out_test_loss=${trained.manifest.heldOutTestLoss}")
                appendLine("runtime_ready=${status.ready}")
                appendLine("runtime_detail=${status.detail}")
                appendLine("numeric_gate=${status.qualityApprovedForBenchmark}")
                appendLine("numeric_gate_reasons=${status.qualityReasons.joinToString(" | ")}")
                appendLine("behavior_gate=${behaviorReport?.eligibleForIntegrationReview ?: false}")
                appendLine("behavior_exact_match=${behaviorReport?.exactMatchRate ?: -1.0}")
                appendLine("behavior_token_f1=${behaviorReport?.meanTokenF1 ?: -1.0}")
                appendLine("behavior_reasons=${behaviorReport?.reasons?.joinToString(" | ") ?: "not run"}")
                appendLine("behavior_failure=${behaviorFailure ?: "none"}")
                appendLine("reply_source=${if (useGuardedRuntime) "guarded_runtime" else "direct_model_probe"}")
                appendLine("interview_count=${interview.size}")
                appendLine("unique_response_count=${interview.map { it.second }.distinct().size}")
                appendLine("dialogue_begin")
                interview.forEach { (question, response) ->
                    appendLine("user=$question")
                    appendLine("kn=$response")
                }
                appendLine("dialogue_end")
                appendLine("first_reply_begin")
                appendLine(reply)
                appendLine("first_reply_end")
            }
            val workspace = System.getenv("GITHUB_WORKSPACE") ?: "."
            val artifact = File(File(workspace, "out").apply { mkdirs() }, "kn-conversation.txt")
            artifact.writeText(report, Charsets.UTF_8)
            println(report)

            assertTrue("KN-004 did not generate any text. See ${artifact.absolutePath}", reply.isNotBlank())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun generateDirect(
        trained: KellvynMultiBlockTrainingResult,
        prompt: String
    ): String {
        val tokenizer = trained.tokenizer
        val prefix = tokenizer.encode(prompt)
        val generated = trained.model.generate(
            prefixTokenIds = prefix,
            maxNewTokens = 96,
            endTokenId = tokenizer.endOfSequenceTokenId
        )
        val continuation = generated.copyOfRange(
            minOf(prefix.size, generated.size),
            generated.size
        )
        return tokenizer.decode(continuation).trim()
    }

    private fun examples(
        split: KellvynTrainingSplit,
        questions: List<String>,
        answer: String,
        prefix: String
    ): List<KellvynInstructionTrainingExample> = questions.mapIndexed { index, question ->
        val id = "$prefix-$index"
        KellvynInstructionTrainingExample(
            id = id,
            prompt = "Pergunta: $question Resposta:",
            completion = answer,
            split = split,
            provenance = KellvynTrainingProvenance(
                permission = KellvynTrainingPermission.OWNER_CREATED,
                licenseId = "owner-created",
                sourceReference = "owner://kn-conversation-probe/$id",
                rightsEvidence = "Exemplo sintético escrito exclusivamente para testar a geração local do KN-004."
            )
        )
    }
}
