package com.kellvyn.assistant

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KellvynSensitiveContentGuardTest {
    @Test
    fun ordinaryKotlinSourceRemainsReadable() {
        assertFalse(KellvynSensitiveContentGuard.containsSensitiveMaterial("class Runtime { fun start() = Unit }"))
    }

    @Test
    fun credentialAssignmentsAndBearerTokensAreBlocked() {
        assertTrue(KellvynSensitiveContentGuard.containsSensitiveMaterial("private const val api_key = \"AbCdEfGh12345678\""))
        assertTrue(KellvynSensitiveContentGuard.containsSensitiveMaterial("Authorization: Bearer abcdefghijklmnopqrstuvwx"))
    }

    @Test
    fun privateKeysAndCommonProviderTokensAreBlocked() {
        assertTrue(KellvynSensitiveContentGuard.containsSensitiveMaterial("-----BEGIN PRIVATE KEY-----"))
        assertTrue(KellvynSensitiveContentGuard.containsSensitiveMaterial("token = ghp_abcdefghijklmnopqrstuvwxyz123456"))
    }
}
