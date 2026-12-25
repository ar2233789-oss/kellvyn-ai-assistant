package com.kellvyn.assistant.neural

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.Locale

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
            KellvynJsonlCorpusReader.read(input)
        }
        val train = selection.examples.filter { it.split == KellvynTrainingSplit.TRAIN }
        val validation = selection.examples.filter { it.split == KellvynTrainingSplit.VALIDATION }
        val test = selection.examples.filter { it.split == KellvynTrainingSplit.TEST }

        assertEquals(1_040, train.size)
        assertEquals(48, validation.size)
        assertEquals(96, test.size)
        val head = KellvynCharacterIntentHead.train(
            examples = train,
            config = KellvynCharacterIntentHead.Config(
                minNgram = 2,
                maxNgram = 4,
                regularizationC = 0.1,
                maximumSweeps = 120,
                stoppingTolerance = 0.001,
                seed = 7L
            )
        )
        val restoredHead = KellvynCharacterIntentHead.readCheckpoint(
            ByteArrayInputStream(head.checkpointBytes())
        )
        assertEquals(head.fingerprint, restoredHead.fingerprint)
        assertEquals(head.trainingFingerprint, restoredHead.trainingFingerprint)
        assertEquals(
            head.predict("bom dia").answer,
            restoredHead.predict("bom dia").answer
        )

        fun normalize(value: String): String =
            value.lowercase(Locale.ROOT)
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
                .trim()
                .replace(Regex("\\s+"), " ")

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
        val calibration = KellvynCharacterIntentCalibration.calibrate(
            head = head,
            validationExamples = validation,
            minimumAcceptedAccuracy = 0.90,
            minimumCoverage = 0.20
        )
        try {
            KellvynCharacterIntentCalibration.calibrate(head, test)
            throw AssertionError("A calibração não pode consumir exemplos TEST.")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("VALIDATION"))
        }

        var exactMatches = 0
        var tokenF1Total = 0.0
        val mismatches = mutableListOf<String>()
        for (example in test) {
            val question = example.prompt
                .removePrefix("Pergunta: ")
                .removeSuffix(" Resposta:")
            val prediction = head.predict(question)
            val expected = normalize(example.completion)
            val actual = normalize(prediction.answer)
            if (actual == expected) {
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
        val testAccepted = calibration?.let { fitted ->
            test.map { example ->
                val question = example.prompt
                    .removePrefix("Pergunta: ")
                    .removeSuffix(" Resposta:")
                val prediction = head.predict(question)
                prediction to (normalize(prediction.answer) == normalize(example.completion))
            }.filter { fitted.accepts(it.first) }
        }.orEmpty()
        val testAcceptedAccuracy = if (testAccepted.isEmpty()) 0.0 else
            testAccepted.count { it.second }.toDouble() / testAccepted.size.toDouble()
        assertTrue(
            "A calibração VALIDATION não produziu threshold válido.",
            calibration != null
        )
        assertTrue(
            "TEST exato abaixo do gate de 68%: $exactMatchRate",
            exactMatchRate >= 0.68
        )
        assertTrue(
            "A precisão das respostas aceitas em TEST ficou abaixo de 80%: $testAcceptedAccuracy",
            testAcceptedAccuracy >= 0.80
        )
        assertTrue(
            "A cobertura aceita em TEST ficou abaixo de 10%: " + testAccepted.size + "/" + test.size,
            testAccepted.size.toDouble() / test.size.toDouble() >= 0.10
        )
        println(
            "KN004_INTENT_HEAD_CALIBRATION " +
                "available=${calibration != null}; " +
                "margin=${calibration?.minimumMargin}; " +
                "validationAccuracy=${calibration?.validationAcceptedAccuracy}; " +
                "validationCoverage=${calibration?.validationCoverage}; " +
                "testAccepted=${testAccepted.size}; " +
                "testCoverage=${testAccepted.size.toDouble() / test.size.toDouble()}; " +
                "testAcceptedAccuracy=$testAcceptedAccuracy; " +
                "validationFingerprint=${calibration?.validationFingerprint}"
        )
        val metricsLine =
            "KN004_INTENT_HEAD_METRICS " +
                "train=${train.size}; validation=${validation.size}; test=${test.size}; " +
                "classes=48; features=character-ngrams-2-4; " +
                "validationExact=$validationAccuracy; " +
                "validationCoverageAtMargin05=$validationCoverageAtMargin05; " +
                "validationAcceptedAccuracyAtMargin05=$validationAcceptedAccuracyAtMargin05; " +
                "testExact=$exactMatchRate; testTokenF1=$meanTokenF1; " +
                "testAccepted=${testAccepted.size}; " +
                "testAcceptedAccuracy=$testAcceptedAccuracy; " +
                "testAcceptedCoverage=${testAccepted.size.toDouble() / test.size.toDouble()}; " +
                "fingerprint=${head.fingerprint}"
        println(metricsLine)
        System.getenv("KN004_INTENT_HEAD_METRICS_PATH")
            ?.takeIf { it.isNotBlank() }
            ?.let { outputPath ->
                val reportFile = File(outputPath)
                reportFile.parentFile?.mkdirs()
                reportFile.writeText(metricsLine + "\n")
            }
        println(
            "KN004_INTENT_HEAD_MISMATCHES " +
                (mismatches.ifEmpty { listOf("none") }.joinToString(" || "))
        )

        assertTrue(
            "O cabeçalho local ficou abaixo do alvo de 68% no TEST: " +
                "exact=$exactMatchRate; F1=$meanTokenF1; fingerprint=${head.fingerprint}",
            exactMatchRate >= 0.68
        )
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
