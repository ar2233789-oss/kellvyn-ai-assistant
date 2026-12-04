package com.kellvyn.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KellvynN8nEndpointPolicyTest {
    @Test
    fun acceptsHttpsProductionWebhook() {
        assertEquals(
            "https://automation.example/webhook/kellvyn/kn/v1",
            KellvynN8nEndpointPolicy.normalize(
                "https://automation.example/webhook/kellvyn/kn/v1"
            )
        )
    }

    @Test
    fun acceptsHttpOnlyForLocalhost() {
        assertEquals(
            "http://127.0.0.1:5678/webhook/kellvyn/kn/v1",
            KellvynN8nEndpointPolicy.normalize(
                "http://127.0.0.1:5678/webhook/kellvyn/kn/v1"
            )
        )
        assertNull(
            KellvynN8nEndpointPolicy.normalize(
                "http://automation.example/webhook/kellvyn/kn/v1"
            )
        )
    }

    @Test
    fun rejectsTestWebhookAndNonWebhookPaths() {
        assertNull(
            KellvynN8nEndpointPolicy.normalize(
                "https://automation.example/webhook-test/kellvyn/kn/v1"
            )
        )
        assertNull(
            KellvynN8nEndpointPolicy.normalize(
                "https://automation.example/rest/workflows"
            )
        )
    }

    @Test
    fun rejectsEmbeddedCredentialsQueryAndFragment() {
        assertNull(
            KellvynN8nEndpointPolicy.normalize(
                "https://admin:password@automation.example/webhook/kn"
            )
        )
        assertNull(
            KellvynN8nEndpointPolicy.normalize(
                "https://automation.example/webhook/kn?token=secret"
            )
        )
        assertNull(
            KellvynN8nEndpointPolicy.normalize(
                "https://automation.example/webhook/kn#fragment"
            )
        )
    }

    @Test
    fun rejectsEncodedPathTraversal() {
        assertNull(
            KellvynN8nEndpointPolicy.normalize(
                "https://automation.example/webhook/%2e%2e/rest/workflows"
            )
        )
    }

    @Test
    fun rejectsDoubleEncodedPathCharacters() {
        assertNull(
            KellvynN8nEndpointPolicy.normalize(
                "https://automation.example/webhook/%252e%252e/rest/workflows"
            )
        )
    }

    @Test
    fun rejectsPathTraversalAndMalformedUrls() {
        assertNull(
            KellvynN8nEndpointPolicy.normalize(
                "https://automation.example/webhook/../rest/workflows"
            )
        )
        assertNull(KellvynN8nEndpointPolicy.normalize("not-a-url"))
        assertNull(KellvynN8nEndpointPolicy.normalize(""))
    }
}
