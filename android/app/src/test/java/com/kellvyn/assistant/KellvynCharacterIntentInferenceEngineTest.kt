package com.kellvyn.assistant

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
    fun approvedIntentRouteReturnsOnlyItsLearnedFinalAnswerInsideTheCentralInferenceContract() = runBlocking {
        val engine = KellvynCharacterIntentInferenceEngine(approvedHead(minimumMargin = 0.0))

        val decision = engine.next(
            history = listOf(user("qual é a cor do morango maduro?")),
            availableTools = emptyList()
        )

        assertEquals(KellvynModelDecision.Final("Vermelho."), decision)
    }

    @Test
    fun approvedIntentRouteAbstainsWhenTheQuestionDoesNotMeetItsCalibratedMargin() = runBlocking {
        val engine = KellvynCharacterIntentInferenceEngine(
            approvedHead(minimumMargin = Double.MAX_VALUE)
        )
        val error = try {
            engine.next(
                history = listOf(user("explique a mecânica quântica avançada")),
                availableTools = emptyList()
            )
            null
        } catch (expected: IllegalStateException) {
            expected
        }

        assertTrue(error?.message?.contains("se absteve") == true)
    }

    @Test
    fun centralKernelDoesNotEnableLegacyOrSpecialistOrchestrationForIntentRoute() = runBlocking {
        val kernel = KellvynCognitiveKernel(
            inference = KellvynCharacterIntentInferenceEngine(
                approvedHead(minimumMargin = 0.0)
            ),
            tools = KellvynToolRegistry(emptyList())
        )

        assertTrue(!kernel.legacyOrchestrationEnabled)
        val result = kernel.process("qual é a cor do morango maduro?")

        assertTrue(result is KellvynAgentResult.Completed)
        assertEquals(
            "Vermelho.",
            (result as KellvynAgentResult.Completed).answer
        )
    }

    private fun approvedHead(minimumMargin: Double): KellvynCharacterIntentHead {
        val provenance = KellvynTrainingProvenance(
            permission = KellvynTrainingPermission.OWNER_CREATED,
            licenseId = "owner-created",
            sourceReference = "unit-test://kn004-intent-runtime",
            rightsEvidence = "Amostras sintéticas criadas localmente para teste do runtime."
        )
        val examples = listOf(
            example("red-1", "Pergunta: qual é a cor do morango maduro? Resposta:", "Vermelho.", provenance),
            example("red-2", "Pergunta: diga a cor de um tomate. Resposta:", "Vermelho.", provenance),
            example("red-3", "Pergunta: escolha vermelho entre vermelho e azul. Resposta:", "Vermelho.", provenance),
            example("blue-1", "Pergunta: qual é a cor do céu limpo? Resposta:", "Azul.", provenance),
            example("blue-2", "Pergunta: diga a cor do oceano. Resposta:", "Azul.", provenance),
            example("blue-3", "Pergunta: escolha azul entre azul e vermelho. Resposta:", "Azul.", provenance)
        )
        val trained = KellvynCharacterIntentHead.train(examples)
        return trained.withBehaviorApproval(
            calibration = KellvynCharacterIntentHead.Calibration(
                minimumMargin = minimumMargin,
                acceptedExamples = 5,
                validationCoverage = 5.0 / 6.0,
                validationAcceptedAccuracy = 0.90
            ),
            testExactAccuracy = 0.68
        )
    }

    private fun example(
        id: String,
        prompt: String,
        completion: String,
        provenance: KellvynTrainingProvenance
    ) = KellvynInstructionTrainingExample(
        id = "kn004_runtime_$id",
        prompt = prompt,
        completion = completion,
        split = KellvynTrainingSplit.TRAIN,
        provenance = provenance
    )

    private fun user(content: String) = KellvynAgentMessage(
        role = KellvynMessageRole.USER,
        trust = KellvynTrustLevel.USER_PROVIDED,
        source = "user",
        content = content
    )
}
