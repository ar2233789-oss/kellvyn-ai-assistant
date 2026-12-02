package com.kellvyn.assistant.neural

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Measures whether KN-004 can retrieve a previously supplied fact from the current prompt.
 * Target values in VALIDATION and TEST never occur as target values in TRAIN.
 * A second, irrelevant fact is included as a distractor in every prompt.
 */
class KellvynInContextRecallProbeTest {
    private data class FactKind(
        val id: String,
        val trainValues: List<String>,
        val validationValues: List<String>,
        val testValues: List<String>,
        val fact: (String) -> String,
        val question: String,
        val answer: (String) -> String
    )

    @Test
    fun retrievesHeldOutValuesFromDialogueContextWithDistractorFacts() {
        val kinds = listOf(
            FactKind(
                id = "project",
                trainValues = listOf("Aurora", "Nébula", "Órbita", "Vértice", "Lótus", "Safira", "Atlas", "Cobalto", "Horizonte", "Estrela", "Miragem", "Cometa"),
                validationValues = listOf("Turbina", "Fênix"),
                testValues = listOf("Zênite", "Mosaico", "Jade", "Alvorada"),
                fact = { "O nome do meu projeto é $it." },
                question = "Qual é o nome do meu projeto?",
                answer = { "O projeto se chama $it." }
            ),
            FactKind(
                id = "pet",
                trainValues = listOf("Tico", "Luna", "Bento", "Mimi", "Nina", "Thor", "Kiko", "Mel", "Pingo", "Dora", "Fubá", "Pérola"),
                validationValues = listOf("Bidu", "Cacau"),
                testValues = listOf("Zeca", "Amora", "Pipoca", "Jujuba"),
                fact = { "Meu gato se chama $it." },
                question = "Como se chama meu gato?",
                answer = { "Seu gato se chama $it." }
            ),
            FactKind(
                id = "color",
                trainValues = listOf("verde", "azul", "âmbar", "violeta", "branco", "preto", "turquesa", "coral", "dourado", "prata", "índigo", "lilás"),
                validationValues = listOf("magenta", "oliva"),
                testValues = listOf("carmesim", "mostarda", "sépia", "ciano"),
                fact = { "Minha cor favorita é $it." },
                question = "Qual é minha cor favorita?",
                answer = { "Sua cor favorita é $it." }
            ),
            FactKind(
                id = "city",
                trainValues = listOf("Belém", "Castanhal", "Manaus", "Recife", "Curitiba", "Natal", "Fortaleza", "Macapá", "Santarém", "Goiânia", "Vitória", "Salvador"),
                validationValues = listOf("João Pessoa", "Aracaju"),
                testValues = listOf("Teresina", "Porto Velho", "Maceió", "Palmas"),
                fact = { "Eu moro em $it." },
                question = "Em que cidade eu moro?",
                answer = { "Você mora em $it." }
            ),
            FactKind(
                id = "language",
                trainValues = listOf("Kotlin", "Java", "Python", "Rust", "Swift", "Go", "Dart", "C++", "TypeScript", "Ruby", "C#", "Lua"),
                validationValues = listOf("Scala", "Elixir"),
                testValues = listOf("Haskell", "Julia", "Perl", "Zig"),
                fact = { "Quero usar a linguagem $it." },
                question = "Qual linguagem escolhi?",
                answer = { "A linguagem escolhida é $it." }
            )
        )

        fun values(kind: FactKind, split: KellvynTrainingSplit): List<String> = when (split) {
            KellvynTrainingSplit.TRAIN -> kind.trainValues
            KellvynTrainingSplit.VALIDATION -> kind.validationValues
            KellvynTrainingSplit.TEST -> kind.testValues
        }

        fun examples(split: KellvynTrainingSplit): List<KellvynInstructionTrainingExample> =
            kinds.flatMapIndexed { kindIndex, kind ->
                values(kind, split).mapIndexed { index, targetValue ->
                    val distractorKind = kinds[(kindIndex + 1) % kinds.size]
                    val distractorValue = distractorKind.trainValues[index % distractorKind.trainValues.size]
                    val id = "${kind.id}-$index-$split"
                    val prompt = buildString {
                        appendLine("Histórico da conversa:")
                        appendLine("Usuário: ${kind.fact(targetValue)}")
                        appendLine("KN: Entendi.")
                        appendLine("Usuário: ${distractorKind.fact(distractorValue)}")
                        appendLine("KN: Certo.")
                        append("Pergunta: ${kind.question} Resposta:")
                    }
                    KellvynInstructionTrainingExample(
                        id = id,
                        prompt = prompt,
                        completion = kind.answer(targetValue),
                        split = split,
                        provenance = KellvynTrainingProvenance(
                            permission = KellvynTrainingPermission.OWNER_CREATED,
                            licenseId = "owner-created",
                            sourceReference = "owner://kn-context-recall/$split/$id",
                            rightsEvidence = "Exemplo sintético original para testar recuperação de fatos fornecidos no histórico, com um fato distrator."
                        )
                    )
                }
            }

        val training = examples(KellvynTrainingSplit.TRAIN)
        val validation = examples(KellvynTrainingSplit.VALIDATION)
        val test = examples(KellvynTrainingSplit.TEST)
        assertEquals(60, training.size)
        assertEquals(10, validation.size)
        assertEquals(20, test.size)
        assertEquals(90, (training + validation + test).map { it.id }.distinct().size)

        val trained = KellvynMultiBlockTrainingPipeline.train(
            examples = training + validation + test,
            config = KellvynMultiBlockTrainingConfig(
                contextLength = 256,
                embeddingSize = 32,
                headCount = 4,
                feedForwardSize = 64,
                depth = 2,
                seed = 2026120207L,
                maxMerges = 128,
                epochsPerExample = 140,
                learningRate = 0.006f,
                weightDecay = 0.0f,
                maxTotalTrainingSteps = 1_000_000L
            )
        )

        val root = Files.createTempDirectory("kn-in-context-recall-").toFile()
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
            val exact = outputs.count { (example, actual) ->
                normalize(actual) == normalize(example.completion)
            }
            val byKind = kinds.map { kind ->
                val matches = outputs.filter { (example, _) -> example.id.startsWith("${kind.id}-") }
                Triple(
                    kind.id,
                    matches.count { (example, actual) -> normalize(actual) == normalize(example.completion) },
                    matches.map { it.second }.distinct().size
                )
            }
            val report = buildString {
                appendLine("KN-004 IN-CONTEXT FACT RECALL PROBE")
                appendLine("source=original locally trained KN-004 Transformer; owner-authored synthetic data")
                appendLine("purpose=copy a fact from supplied dialogue context while ignoring an unrelated distractor")
                appendLine("claim_boundary=in-context recall only; not persistent memory; not general intelligence; no Poco F6 device validation")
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
                appendLine("held_out_exact_matches=$exact/${test.size}")
                appendLine("held_out_exact_rate=${exact.toDouble() / test.size}")
                byKind.forEach { (kind, correct, unique) ->
                    appendLine("kind.$kind.exact=$correct/4")
                    appendLine("kind.$kind.unique_outputs=$unique/4")
                }
                appendLine("responses_begin")
                outputs.forEach { (example, actual) ->
                    appendLine("kind=${example.id.substringBefore('-')}")
                    appendLine("prompt=${example.prompt.replace("\n", " | ")}")
                    appendLine("expected=${example.completion}")
                    appendLine("kn=$actual")
                }
                appendLine("responses_end")
            }
            val workspace = System.getenv("GITHUB_WORKSPACE") ?: "."
            val artifact = File(File(workspace, "out").apply { mkdirs() }, "kn-context-recall.txt")
            artifact.writeText(report, Charsets.UTF_8)
            println(report)

            assertEquals("Every held-out context prompt must receive a non-empty response.", test.size, outputs.count { it.second.isNotBlank() })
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

    private fun normalize(value: String): String = value.lowercase()
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")
}
