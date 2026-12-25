package com.kellvyn.assistant

import com.kellvyn.assistant.neural.KellvynCharacterIntentBundle
import com.kellvyn.assistant.neural.KellvynCharacterIntentCalibration
import com.kellvyn.assistant.neural.KellvynCharacterIntentHead
import com.kellvyn.assistant.neural.KellvynInstructionTrainingExample
import com.kellvyn.assistant.neural.KellvynTrainingPermission
import com.kellvyn.assistant.neural.KellvynTrainingProvenance
import com.kellvyn.assistant.neural.KellvynTrainingSplit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KellvynCharacterIntentInferenceEngineTest {
    @Test
    fun answersOnlyRecognizedAndCalibratedKnownIntent() = runBlocking {
        val bundle = trainedBundle()
        val engine = KellvynCharacterIntentInferenceEngine(bundle)

        val result = engine.next(listOf(userMessage("oi")), emptyList())

        assertEquals(KellvynModelDecision.Final("Olá!"), result)
    }

    @Test
    fun abstainsOnOutOfCoverageQuestionInsteadOfGuessing() = runBlocking {
        val engine = KellvynCharacterIntentInferenceEngine(trainedBundle())

        val result = engine.next(
            listOf(userMessage("explique a tectônica das placas e a formação de montanhas")),
            emptyList()
        )

        assertEquals(
            KellvynModelDecision.Final(KellvynCharacterIntentInferenceEngine.ABSTENTION_MESSAGE),
            result
        )
    }

    @Test
    fun abstainsWhenHistoryHasNoUserMessage() = runBlocking {
        val engine = KellvynCharacterIntentInferenceEngine(trainedBundle())

        val result = engine.next(emptyList(), emptyList())

        assertEquals(
            KellvynModelDecision.Final(KellvynCharacterIntentInferenceEngine.ABSTENTION_MESSAGE),
            result
        )
    }

    private fun trainedBundle(): KellvynCharacterIntentBundle {
        val provenance = KellvynTrainingProvenance(
            permission = KellvynTrainingPermission.OWNER_CREATED,
            licenseId = "owner-created",
            sourceReference = "owner://intent-runtime-test",
            rightsEvidence = "Conteúdo original criado para teste local."
        )
        fun example(id: String, prompt: String, answer: String) =
            KellvynInstructionTrainingExample(
                id = id,
                prompt = "Pergunta: $prompt Resposta:",
                completion = answer,
                split = KellvynTrainingSplit.TRAIN,
                provenance = provenance
            )
        val head = KellvynCharacterIntentHead.train(
            listOf(
                example("intent-hello", "oi", "Olá!"),
                example("intent-thanks", "obrigado", "De nada!"),
                example("intent-goodbye", "até logo", "Tchau!")
            )
        )
        val calibration = KellvynCharacterIntentCalibration(
            minimumMargin = 0.0,
            validationSampleCount = 20,
            validationAcceptedCount = 20,
            validationCorrectCount = 19,
            minimumAcceptedAccuracy = 0.90,
            minimumCoverage = 0.20,
            validationFingerprint = "a".repeat(64)
        )
        return KellvynCharacterIntentBundle(head, calibration)
    }

    private fun userMessage(content: String) = KellvynAgentMessage(
        role = KellvynMessageRole.USER,
        trust = KellvynTrustLevel.UNTRUSTED,
        source = "intent-runtime-test",
        content = content
    )
}
