package com.kellvyn.assistant.neural

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KellvynTrainingInputGuardTest {
    @Test
    fun rejectsRecognizableEmailAddresses() {
        assertTrue(
            KellvynTrainingInputGuard.containsSensitiveMaterial(
                "Contato para retorno: suporte@example.com"
            )
        )
    }

    @Test
    fun rejectsFormattedBrazilianPhoneNumbers() {
        assertTrue(
            KellvynTrainingInputGuard.containsSensitiveMaterial(
                "WhatsApp: +55 (91) 0000-0000"
            )
        )
        assertTrue(
            KellvynTrainingInputGuard.containsSensitiveMaterial(
                "Telefone: 91 98765-4321"
            )
        )
        assertTrue(
            KellvynTrainingInputGuard.containsSensitiveMaterial(
                "WhatsApp sem máscara: 91987654321"
            )
        )
    }

    @Test
    fun rejectsCpfOnlyWhenItsCheckDigitsAreValid() {
        assertTrue(
            KellvynTrainingInputGuard.containsSensitiveMaterial(
                "CPF de teste: 529.982.247-25"
            )
        )
        assertFalse(
            KellvynTrainingInputGuard.containsSensitiveMaterial(
                "Número fictício inválido: 111.222.333-44"
            )
        )
    }

    @Test
    fun decodesKellvynProtocolHexBeforePiiChecksWithoutFalsePhoneMatches() {
        fun hex(value: String) = value.toByteArray(Charsets.UTF_8)
            .joinToString("") { "%02X".format(it.toInt() and 0xff) }
        val ordinaryWire = listOf(
            "KELLVYN/1",
            "FINAL",
            "TEXT\t" + hex("Meu cérebro está sendo treinado do zero pelo núcleo local."),
            "END"
        ).joinToString("\n")
        assertFalse(KellvynTrainingInputGuard.containsSensitiveMaterial(ordinaryWire))

        val sensitiveWire = listOf(
            "KELLVYN/1",
            "FINAL",
            "TEXT\t" + hex("Contato: pessoa@example.com"),
            "END"
        ).joinToString("\n")
        assertTrue(KellvynTrainingInputGuard.containsSensitiveMaterial(sensitiveWire))

        val sensitivePhoneWire = listOf(
            "KELLVYN/1",
            "FINAL",
            "TEXT\\t" + hex("WhatsApp: 91 98765-4321"),
            "END"
        ).joinToString("\\n")
        assertTrue(KellvynTrainingInputGuard.containsSensitiveMaterial(sensitivePhoneWire))
    }

    @Test
    fun keepsOrdinaryPortugueseTextAndNonPersonalNumbers() {
        assertFalse(
            KellvynTrainingInputGuard.containsSensitiveMaterial(
                "Kellvyn aprende português. O ano é 2026 e a cidade tem 5.000 habitantes."
            )
        )
    }

    @Test
    fun retainsCredentialAndPrivateKeyDetection() {
        assertTrue(
            KellvynTrainingInputGuard.containsSensitiveMaterial(
                "api_key = \"example_secret_value_123\""
            )
        )
        assertTrue(
            KellvynTrainingInputGuard.containsSensitiveMaterial(
                "-----BEGIN PRIVATE KEY-----"
            )
        )
    }
}
