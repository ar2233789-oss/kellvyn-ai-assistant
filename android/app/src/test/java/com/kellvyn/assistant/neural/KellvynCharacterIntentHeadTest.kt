package com.kellvyn.assistant.neural

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.text.Normalizer

// The classifier consumes the full TRAIN partition but uses neither BPE nor Transformer epochs.
// Disable those unrelated budgets; VALIDATION and TEST remain the original held-out splits.
private fun readIntentHeadCorpus(input: java.io.InputStream) =
    KellvynJsonlCorpusReader.read(
        input = input,
        config = KellvynMultiBlockTrainingConfig(maxMerges = 0, epochsPerExample = 1)
    )

class KellvynCharacterIntentHeadTest {
    @Test
    fun localHeadIsTrainedOnlyFromTrainAndClassifiesHeldOutIntentFamilies() {
        val corpusPath = System.getenv("KN004_CORPUS_PATH")
        assumeTrue(
            "O corpus integral é gerado somente no workflow de validação.",
            !corpusPath.isNullOrBlank()
        )
        val corpus = File(requireNotNull(corpusPath))
        assumeTrue("Corpus gerado não encontrado: $corpus", corpus.isFile)

        val selection = FileInputStream(corpus).use { input ->
            readIntentHeadCorpus(input)
        }
        val train = selection.examples.filter { it.split == KellvynTrainingSplit.TRAIN }
        val validation = selection.examples.filter { it.split == KellvynTrainingSplit.VALIDATION }
        val test = selection.examples.filter { it.split == KellvynTrainingSplit.TEST }

        assertTrue(train.size in 1_200..1_800)
        assertEquals(240, validation.size)
        assertTrue(test.size in 400..480)
        val head = KellvynCharacterIntentHead.train(
            examples = train,
            // Chosen from the parallel VALIDATION-only sweep: best exact accuracy
            // among the measured candidates, with >=90% precision on accepted examples.
            config = KellvynCharacterIntentHead.Config(
                minNgram = 2,
                maxNgram = 5,
                regularizationC = 0.1,
                maximumSweeps = 120,
                stoppingTolerance = 0.001,
                seed = 7L,
                wordFeatureWeight = 0.5
            )
        )

        fun normalize(value: String): String =
            value.lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
                .replace(Regex("\\s+"), " ")

        assertTrue("O cabeçalho precisa persistir recursos lexicais.", head.wordFeatureCount > 0)
        val validationResults = validation.map { example ->
            val question = example.prompt
                .removePrefix("Pergunta: ")
                .removeSuffix(" Resposta:")
            val prediction = head.predict(question)
            prediction to (normalize(prediction.answer) == normalize(example.completion))
        }
        val validationAccuracy = validationResults.count { it.second }.toDouble() /
            validationResults.size.toDouble()
        val validationCoverageAtMargin05 =
            validationResults.count { it.first.margin >= 0.05 }.toDouble() /
                validationResults.size.toDouble()
        val validationAcceptedAccuracyAtMargin05 = validationResults
            .filter { it.first.margin >= 0.05 }
            .let { accepted ->
                if (accepted.isEmpty()) 0.0 else
                    accepted.count { it.second }.toDouble() / accepted.size.toDouble()
            }

        // Calibrate abstention from VALIDATION only. Choose the lowest score margin
        // that achieves at least 90% accepted accuracy while retaining at least five
        // calibration examples. TEST is not consulted when selecting this threshold.
        val calibratedMargin = validationResults
            .map { it.first.margin }
            .distinct()
            .sorted()
            .firstOrNull { threshold ->
                val accepted = validationResults.filter { it.first.margin >= threshold }
                accepted.size >= 12 &&
                    accepted.count { it.second }.toDouble() / accepted.size.toDouble() >= 0.90
            } ?: Double.POSITIVE_INFINITY
        val calibratedValidationAccepted = validationResults.filter {
            it.first.margin >= calibratedMargin
        }
        val calibratedValidationCoverage = calibratedValidationAccepted.size.toDouble() /
            validationResults.size.toDouble()
        val calibratedValidationAccuracy = calibratedValidationAccepted.let { accepted ->
            if (accepted.isEmpty()) 0.0 else
                accepted.count { it.second }.toDouble() / accepted.size.toDouble()
        }

        var exactMatches = 0
        val testResults = mutableListOf<Pair<KellvynCharacterIntentHead.Prediction, Boolean>>()
        var tokenF1Total = 0.0
        val mismatches = mutableListOf<String>()
        for (example in test) {
            val question = example.prompt
                .removePrefix("Pergunta: ")
                .removeSuffix(" Resposta:")
            val prediction = head.predict(question)
            val expected = normalize(example.completion)
            val actual = normalize(prediction.answer)
            val isExact = actual == expected
            testResults += prediction to isExact
            if (isExact) {
                exactMatches++
            } else {
                mismatches +=
                    "${example.id}: expected='${example.completion.trim()}' " +
                    "actual='${prediction.answer}' margin=${prediction.margin}"
            }
            tokenF1Total += tokenF1(actual, expected)
        }
        val exactMatchRate = exactMatches.toDouble() / test.size.toDouble()
        val meanTokenF1 = tokenF1Total / test.size.toDouble()
        val calibratedTestAccepted = testResults.filter {
            it.first.margin >= calibratedMargin
        }
        val calibratedTestCoverage = calibratedTestAccepted.size.toDouble() / test.size.toDouble()
        val calibratedTestAccuracy = calibratedTestAccepted.let { accepted ->
            if (accepted.isEmpty()) 0.0 else
                accepted.count { it.second }.toDouble() / accepted.size.toDouble()
        }
        println(
            "KN004_INTENT_HEAD_METRICS " +
                "train=${train.size}; validation=${validation.size}; test=${test.size}; " +
                "classes=48; features=character-ngrams-2-5; " +
                "validationExact=$validationAccuracy; " +
                "validationCoverageAtMargin05=$validationCoverageAtMargin05; " +
                "validationAcceptedAccuracyAtMargin05=$validationAcceptedAccuracyAtMargin05; " +
                "calibratedMargin90=$calibratedMargin; " +
                "calibratedValidationCoverage=$calibratedValidationCoverage; " +
                "calibratedValidationAcceptedAccuracy=$calibratedValidationAccuracy; " +
                "calibratedTestCoverage=$calibratedTestCoverage; " +
                "calibratedTestAcceptedAccuracy=$calibratedTestAccuracy; " +
                "testExact=$exactMatchRate; testTokenF1=$meanTokenF1; " +
                "fingerprint=${head.fingerprint}"
        )
        println(
            "KN004_INTENT_HEAD_MISMATCHES " +
                (mismatches.ifEmpty { listOf("none") }.joinToString(" || "))
        )

        assertTrue(
            "O cabeçalho local ficou abaixo do alvo de 68% no TEST: " +
                "exact=$exactMatchRate; F1=$meanTokenF1; fingerprint=${head.fingerprint}",
            exactMatchRate >= 0.68
        )
        val approvedCalibration = head.calibrate(validation)
        assertTrue(
            "A calibração VALIDATION não atingiu 90% com pelo menos cinco aceitos: " +
                "accepted=${approvedCalibration.acceptedExamples}; " +
                "accuracy=${approvedCalibration.validationAcceptedAccuracy}",
            approvedCalibration.isUsable
        )
        assertEquals(calibratedMargin, approvedCalibration.minimumMargin, 1.0e-12)
        assertEquals(
            calibratedValidationAccepted.size,
            approvedCalibration.acceptedExamples
        )
        assertEquals(
            calibratedValidationAccuracy,
            approvedCalibration.validationAcceptedAccuracy,
            1.0e-12
        )
        val approvedHead = head.withBehaviorApproval(
            calibration = approvedCalibration,
            testExactAccuracy = exactMatchRate
        )
        val outputPath = System.getenv("KN004_INTENT_HEAD_OUTPUT_PATH")
        if (!outputPath.isNullOrBlank()) {
            val outputFile = File(outputPath)
            outputFile.parentFile?.mkdirs()
            FileOutputStream(outputFile).use { output ->
                approvedHead.writeCheckpoint(output)
            }
            check(outputFile.isFile && outputFile.length() > 0L) {
                "O checkpoint aprovado do cabeçalho KN-004 não foi gerado."
            }
            println(
                "KN004_INTENT_HEAD_CHECKPOINT " +
                    "path=$outputPath; bytes=${outputFile.length()}; " +
                    "fingerprint=${approvedHead.fingerprint}; " +
                    "trainingFingerprint=${approvedHead.trainingFingerprint}; " +
                    "testExact=$exactMatchRate; " +
                    "validationAccepted=${approvedCalibration.acceptedExamples}; " +
                    "validationAcceptedAccuracy=${approvedCalibration.validationAcceptedAccuracy}"
            )
        }
        val smokePath = System.getenv("KN004_INTENT_HEAD_SMOKE_PATH")
        if (!smokePath.isNullOrBlank()) {
            fun toAndroidInput(value: String): String =
                Normalizer.normalize(
                    value.lowercase(Locale.ROOT),
                    Normalizer.Form.NFKD
                )
                    .replace(Regex("[\\p{M}]"), "")
                    .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                    .trim()
                    .replace(Regex("\\s+"), " ")
            val smokeExample = validation.firstOrNull { example ->
                val rawQuestion = example.prompt
                    .removePrefix("Pergunta: ")
                    .removeSuffix(" Resposta:")
                val androidQuestion = toAndroidInput(rawQuestion)
                val prediction = approvedHead.predictApproved(androidQuestion)
                prediction != null &&
                    KellvynCharacterIntentHead.answersMatch(
                        prediction.answer,
                        example.completion
                    )
            } ?: error("Não existe exemplo VALIDATION aceito após a normalização do Android.")
            val rawQuestion = smokeExample.prompt
                .removePrefix("Pergunta: ")
                .removeSuffix(" Resposta:")
            val smokeQuestion = toAndroidInput(rawQuestion)
            val smokeFile = File(smokePath)
            smokeFile.parentFile?.mkdirs()
            smokeFile.writeText(smokeQuestion + "\n" + smokeExample.completion.trim() + "\n")
            println(
                "KN004_INTENT_HEAD_SMOKE " +
                    "question=$smokeQuestion; expected=${smokeExample.completion.trim()}; " +
                    "margin=${approvedHead.predictApproved(smokeQuestion)?.margin}"
            )
        }
    }

    @Test
    fun intentHeadHyperparameterCandidateIsRankedUsingValidationOnly() {
        val profile = System.getenv("KN004_HEAD_SWEEP_PROFILE")?.trim()?.lowercase().orEmpty()
        assumeTrue("Executado apenas na varredura paralela do cabeçalho.", profile.isNotBlank())
        val corpusPath = System.getenv("KN004_CORPUS_PATH")
        assumeTrue("Corpus integral ausente.", !corpusPath.isNullOrBlank())
        val selection = FileInputStream(File(requireNotNull(corpusPath))).use {
            readIntentHeadCorpus(it)
        }
        val train = selection.examples.filter { it.split == KellvynTrainingSplit.TRAIN }
        val validation = selection.examples.filter { it.split == KellvynTrainingSplit.VALIDATION }
        assertTrue(train.size in 1_200..1_800)
        assertEquals(240, validation.size)

        val config = when (profile) {
            "baseline" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 4, regularizationC = 0.1,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L,
                wordFeatureWeight = 1.0
            )
            "word-half" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 4, regularizationC = 0.1,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L,
                wordFeatureWeight = 0.5
            )
            "word-double" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 4, regularizationC = 0.1,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L,
                wordFeatureWeight = 2.0
            )
            "word-triple" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 4, regularizationC = 0.1,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L,
                wordFeatureWeight = 3.0
            )
            "wide-ngrams" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 5, regularizationC = 0.1,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L
            )
            "wide-higher-c" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 5, regularizationC = 0.2,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L
            )
            "wide-lower-c" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 5, regularizationC = 0.05,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L
            )
            "wide-word-half" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 5, regularizationC = 0.1,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L,
                wordFeatureWeight = 0.5
            )
            "wide-word-double" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 5, regularizationC = 0.1,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L,
                wordFeatureWeight = 2.0
            )
            "wide-more-sweeps" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 5, regularizationC = 0.1,
                maximumSweeps = 240, stoppingTolerance = 0.0001, seed = 7L
            )
            "unigram-wide" -> KellvynCharacterIntentHead.Config(
                minNgram = 1, maxNgram = 5, regularizationC = 0.1,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L
            )
            "unigram-long" -> KellvynCharacterIntentHead.Config(
                minNgram = 1, maxNgram = 6, regularizationC = 0.1,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L
            )
            "short-ngrams" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 3, regularizationC = 0.1,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L
            )
            "higher-c" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 4, regularizationC = 0.2,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L
            )
            "lower-c" -> KellvynCharacterIntentHead.Config(
                minNgram = 2, maxNgram = 4, regularizationC = 0.05,
                maximumSweeps = 120, stoppingTolerance = 0.001, seed = 7L
            )
            else -> error("Perfil de cabeçalho desconhecido: $profile")
        }
        val head = KellvynCharacterIntentHead.train(train, config)
        val calibration = head.calibrate(validation)
        println(
            "KN004_HEAD_VALIDATION_SWEEP profile=$profile; " +
                "exact=${validation.count { example ->
                    val question = example.prompt.removePrefix("Pergunta: ").removeSuffix(" Resposta:")
                    KellvynCharacterIntentHead.answersMatch(
                        head.predict(question).answer, example.completion
                    )
                }.toDouble() / validation.size}; " +
                "accepted=${calibration.acceptedExamples}; " +
                "coverage=${calibration.validationCoverage}; " +
                "acceptedAccuracy=${calibration.validationAcceptedAccuracy}; " +
                "margin=${calibration.minimumMargin}; fingerprint=${head.fingerprint}"
        )
        assertTrue("A margem calibrada deve ser finita.", calibration.minimumMargin.isFinite())
        assertTrue("O cabeçalho precisa preservar a amostra mínima.", calibration.acceptedExamples >= 5)
        assertTrue("A seleção deve manter pelo menos 12 exemplos e 90% de precisão.", calibration.acceptedExamples >= 12 && calibration.validationAcceptedAccuracy >= 0.90)
    }
    @Test
    fun lexicalFeatureWeightChangesTheLearnedHeadAndRemainsInItsCheckpoint() {
        val corpusPath = System.getenv("KN004_CORPUS_PATH")
        assumeTrue("Corpus integral ausente.", !corpusPath.isNullOrBlank())
        val selection = FileInputStream(File(requireNotNull(corpusPath))).use {
            readIntentHeadCorpus(it)
        }
        val train = selection.examples.filter { it.split == KellvynTrainingSplit.TRAIN }
        val base = KellvynCharacterIntentHead.train(
            train,
            KellvynCharacterIntentHead.Config(wordFeatureWeight = 1.0)
        )
        val lexical = KellvynCharacterIntentHead.train(
            train,
            KellvynCharacterIntentHead.Config(wordFeatureWeight = 2.0)
        )
        assertTrue(base.wordFeatureCount > 0)
        assertTrue(lexical.wordFeatureCount > 0)
        assertTrue(base.fingerprint != lexical.fingerprint)

        val bytes = ByteArrayOutputStream().use { output ->
            lexical.writeCheckpoint(output)
            output.toByteArray()
        }
        val restored = KellvynCharacterIntentHead.readCheckpoint(ByteArrayInputStream(bytes))
        assertEquals(lexical.fingerprint, restored.fingerprint)
        assertEquals(lexical.wordFeatureCount, restored.wordFeatureCount)
    }

    @Test
    fun unigramAndSixgramFeaturesAreSupportedAndSurviveCheckpointRoundTrip() {
        val provenance = KellvynTrainingProvenance(
            permission = KellvynTrainingPermission.OWNER_CREATED,
            licenseId = "owner-created",
            sourceReference = "unit-test://kn004-intent-ngram-range",
            rightsEvidence = "Amostras sintéticas criadas localmente para teste de n-gramas."
        )
        val train = listOf(
            instruction("red-1", "Pergunta: qual é a cor do morango maduro? Resposta:", "Vermelho.", provenance),
            instruction("red-2", "Pergunta: diga a cor de um tomate. Resposta:", "Vermelho.", provenance),
            instruction("red-3", "Pergunta: escolha vermelho entre vermelho e azul. Resposta:", "Vermelho.", provenance),
            instruction("blue-1", "Pergunta: qual é a cor do céu limpo? Resposta:", "Azul.", provenance),
            instruction("blue-2", "Pergunta: diga a cor do oceano. Resposta:", "Azul.", provenance),
            instruction("blue-3", "Pergunta: escolha azul entre azul e vermelho. Resposta:", "Azul.", provenance)
        )
        val candidate = KellvynCharacterIntentHead.train(
            train,
            KellvynCharacterIntentHead.Config(minNgram = 1, maxNgram = 6)
        )
        val bytes = ByteArrayOutputStream().use { output ->
            candidate.writeCheckpoint(output)
            output.toByteArray()
        }
        val restored = KellvynCharacterIntentHead.readCheckpoint(ByteArrayInputStream(bytes))
        assertEquals(candidate.fingerprint, restored.fingerprint)
        assertEquals(candidate.wordFeatureCount, restored.wordFeatureCount)
    }

    @Test
    fun answerNormalizationPreservesWordsAndDistinguishesDifferentAnswers() {
        assertTrue(KellvynCharacterIntentHead.answersMatch("Olá, Kellvyn!", "Olá Kellvyn."))
        assertTrue(KellvynCharacterIntentHead.answersMatch("O número é 42.", "O número é 42"))
        assertTrue(!KellvynCharacterIntentHead.answersMatch("Azul.", "Vermelho."))
    }

    @Test
    fun localHeadRejectsValidationOrTestExamplesDuringTraining() {
        val provenance = KellvynTrainingProvenance(
            permission = KellvynTrainingPermission.OWNER_CREATED,
            licenseId = "owner-created",
            sourceReference = "unit-test",
            rightsEvidence = "Dados originais criados para teste local."
        )
        val training = KellvynInstructionTrainingExample(
            id = "kn004_intent_train",
            prompt = "Pergunta: oi Resposta:",
            completion = " Olá.",
            split = KellvynTrainingSplit.TRAIN,
            provenance = provenance
        )
        val validation = training.copy(
            id = "kn004_intent_validation",
            prompt = "Pergunta: bom dia Resposta:",
            split = KellvynTrainingSplit.VALIDATION
        )
        val test = training.copy(
            id = "kn004_intent_test",
            prompt = "Pergunta: até logo Resposta:",
            completion = " Até mais.",
            split = KellvynTrainingSplit.TEST
        )
        val error = try {
            KellvynCharacterIntentHead.train(listOf(training, validation, test))
            null
        } catch (expected: IllegalArgumentException) {
            expected
        }
        assertTrue(error?.message?.contains("somente exemplos TRAIN") == true)
    }


    @Test
    fun approvedHeadCheckpointRoundTripsAndRejectsCorruptedBytes() {
        val provenance = KellvynTrainingProvenance(
            permission = KellvynTrainingPermission.OWNER_CREATED,
            licenseId = "owner-created",
            sourceReference = "unit-test://kn004-intent-checkpoint",
            rightsEvidence = "Amostras sintéticas criadas localmente para teste do checkpoint."
        )
        val train = listOf(
            instruction("red-1", "Pergunta: qual é a cor do morango maduro? Resposta:", "Vermelho.", provenance),
            instruction("red-2", "Pergunta: diga a cor de um tomate. Resposta:", "Vermelho.", provenance),
            instruction("red-3", "Pergunta: escolha vermelho entre vermelho e azul. Resposta:", "Vermelho.", provenance),
            instruction("blue-1", "Pergunta: qual é a cor do céu limpo? Resposta:", "Azul.", provenance),
            instruction("blue-2", "Pergunta: diga a cor do oceano. Resposta:", "Azul.", provenance),
            instruction("blue-3", "Pergunta: escolha azul entre azul e vermelho. Resposta:", "Azul.", provenance)
        )
        val trained = KellvynCharacterIntentHead.train(train)
        assertTrue(trained.predictApproved("qual é a cor do morango maduro?") == null)

        val calibrated = trained.withBehaviorApproval(
            calibration = KellvynCharacterIntentHead.Calibration(
                minimumMargin = 0.0,
                acceptedExamples = 12,
                validationCoverage = 0.75,
                validationAcceptedAccuracy = 0.90
            ),
            testExactAccuracy = 0.68
        )
        assertTrue(calibrated.approvedForRouting)

        val bytes = ByteArrayOutputStream().use { output ->
            calibrated.writeCheckpoint(output)
            output.toByteArray()
        }
        val restored = KellvynCharacterIntentHead.readCheckpoint(ByteArrayInputStream(bytes))

        assertTrue(restored.approvedForRouting)
        assertEquals(calibrated.fingerprint, restored.fingerprint)
        assertEquals(calibrated.wordFeatureCount, restored.wordFeatureCount)
        assertEquals(calibrated.trainingFingerprint, restored.trainingFingerprint)
        assertEquals(12, restored.validationAcceptedExamples)
        assertEquals(0.75, restored.validationCoverage, 0.000001)
        assertEquals(0.90, restored.validationAcceptedAccuracy, 0.000001)
        assertEquals(0.68, restored.heldOutTestExactAccuracy, 0.000001)
        assertTrue(restored.predictApproved("qual é a cor do morango maduro?") != null)

        val corrupted = bytes.copyOf()
        corrupted[corrupted.lastIndex / 2] = (corrupted[corrupted.lastIndex / 2].toInt() xor 0x01).toByte()
        val error = try {
            KellvynCharacterIntentHead.readCheckpoint(ByteArrayInputStream(corrupted))
            null
        } catch (expected: IllegalArgumentException) {
            expected
        }
        assertTrue(error?.message?.contains("integridade") == true)
    }

    private fun instruction(
        id: String,
        prompt: String,
        completion: String,
        provenance: KellvynTrainingProvenance
    ) = KellvynInstructionTrainingExample(
        id = "kn004_intent_$id",
        prompt = prompt,
        completion = completion,
        split = KellvynTrainingSplit.TRAIN,
        provenance = provenance
    )

    private fun tokenF1(actual: String, expected: String): Double {
        val predicted = actual.split(' ').filter { it.isNotBlank() }
        val reference = expected.split(' ').filter { it.isNotBlank() }
        if (predicted.isEmpty() || reference.isEmpty()) return 0.0
        val remaining = reference.toMutableList()
        var overlap = 0
        for (token in predicted) {
            val index = remaining.indexOf(token)
            if (index >= 0) {
                overlap++
                remaining.removeAt(index)
            }
        }
        if (overlap == 0) return 0.0
        val precision = overlap.toDouble() / predicted.size.toDouble()
        val recall = overlap.toDouble() / reference.size.toDouble()
        return 2.0 * precision * recall / (precision + recall)
    }
}
