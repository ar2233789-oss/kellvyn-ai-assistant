package com.kellvyn.assistant.neural

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class KellvynLearningRateScheduleTest {
    private val base = 0.006f

    private fun config(schedule: KellvynLearningRateSchedule) = KellvynMultiBlockTrainingConfig(
        learningRate = base,
        learningRateSchedule = schedule,
        warmupFraction = 0.05f,
        finalLearningRateFraction = 0.10f
    )

    private fun rate(config: KellvynMultiBlockTrainingConfig, step: Long, total: Long): Float =
        KellvynMultiBlockTrainingPipeline.scheduledLearningRate(config, step, total)

    @Test
    fun constantScheduleNeverChangesTheRate() {
        val constant = config(KellvynLearningRateSchedule.CONSTANT)
        for (step in listOf(0L, 1L, 500L, 999L)) {
            assertEquals(base, rate(constant, step, 1_000L), 0.0f)
        }
    }

    @Test
    fun warmupStartsSmallAndReachesThePeak() {
        val schedule = config(KellvynLearningRateSchedule.WARMUP_COSINE)
        assertTrue(rate(schedule, 0L, 1_000L) < base / 10f)
        // 5% de 1.000 passos = 50 passos de aquecimento: o passo 49 já está no pico.
        assertEquals(base, rate(schedule, 49L, 1_000L), base * 1e-4f)
        assertEquals(base, rate(schedule, 50L, 1_000L), base * 1e-4f)
    }

    @Test
    fun rateNeverLeavesTheAllowedRangeAndDecaysAfterWarmup() {
        val schedule = config(KellvynLearningRateSchedule.WARMUP_COSINE)
        var previous = Float.MAX_VALUE
        for (step in 0L until 1_000L) {
            val value = rate(schedule, step, 1_000L)
            assertTrue(value in 0.000001f..base)
            if (step >= 50L) {
                assertTrue("a taxa deve cair depois do aquecimento", value <= previous + 1e-9f)
                previous = value
            }
        }
    }

    @Test
    fun lastStepIsCloseToTheConfiguredFloor() {
        val schedule = config(KellvynLearningRateSchedule.WARMUP_COSINE)
        assertEquals(base * 0.10f, rate(schedule, 999L, 1_000L), base * 0.01f)
    }

    @Test
    fun singleStepTrainingDoesNotDivideByZero() {
        val schedule = config(KellvynLearningRateSchedule.WARMUP_COSINE)
        val value = rate(schedule, 0L, 1L)
        assertTrue(value in 0.000001f..base)
    }

    @Test
    fun seedCorpusProfileUsesTheMeasuredSettings() {
        val profile = KellvynMultiBlockTrainingConfig.seedCorpusProfile()
        assertEquals(KellvynLearningRateSchedule.WARMUP_COSINE, profile.learningRateSchedule)
        assertEquals(384, profile.maxMerges)
        assertEquals(6, profile.epochsPerExample)
        assertEquals(0.006f, profile.learningRate, 0.0f)
    }

    @Test
    fun invalidScheduleFractionsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            KellvynMultiBlockTrainingConfig(warmupFraction = 0.9f)
        }
        assertThrows(IllegalArgumentException::class.java) {
            KellvynMultiBlockTrainingConfig(finalLearningRateFraction = 1.5f)
        }
    }

    @Test
    fun negativeStepsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            rate(config(KellvynLearningRateSchedule.WARMUP_COSINE), -1L, 10L)
        }
    }
}
