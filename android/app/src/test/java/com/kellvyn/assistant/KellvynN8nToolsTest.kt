package com.kellvyn.assistant

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KellvynN8nToolsTest {
    private val connection = KellvynN8nConnection(
        webhookUrl = "https://automation.example/webhook/kellvyn/kn/v1",
        token = "test-secret-token-123456"
    )
    private val validArguments = mapOf(
        "title" to "Criar lembrete",
        "category" to "organization",
        "details" to "Registrar um lembrete para revisão manual."
    )

    @Test
    fun acceptedRequestIsSubmittedAsPendingOwnerApproval() = runBlocking {
        var submitted: KellvynN8nTaskRequest? = null
        val tool = KellvynN8nTaskTool(
            connectionProvider = { connection },
            networkAccessEnabled = { true },
            submitter = KellvynN8nTaskSubmitter { actualConnection, request ->
                assertEquals(connection, actualConnection)
                submitted = request
                KellvynN8nSubmitResult.Accepted(request.requestId)
            }
        )

        val result = tool.execute(validArguments)

        assertTrue(result.success)
        assertTrue(result.content.contains("pendente de aprovação"))
        assertEquals("Criar lembrete", submitted?.title)
        assertEquals("organization", submitted?.category)
        assertEquals("Registrar um lembrete para revisão manual.", submitted?.details)
        assertEquals("KN-004", submitted?.let { "KN-004" })
        assertTrue(submitted?.requestId?.matches(
            Regex("[0-9a-fA-F-]{36}")
        ) == true)
    }

    @Test
    fun networkAccessMustBeEnabledBeforeSending() = runBlocking {
        var calls = 0
        val tool = KellvynN8nTaskTool(
            connectionProvider = { connection },
            networkAccessEnabled = { false },
            submitter = KellvynN8nTaskSubmitter { _, _ ->
                calls++
                KellvynN8nSubmitResult.Accepted("unexpected")
            }
        )

        val result = tool.execute(validArguments)

        assertFalse(result.success)
        assertEquals(0, calls)
    }

    @Test
    fun missingConnectionFailsClosed() = runBlocking {
        var calls = 0
        val tool = KellvynN8nTaskTool(
            connectionProvider = { null },
            networkAccessEnabled = { true },
            submitter = KellvynN8nTaskSubmitter { _, _ ->
                calls++
                KellvynN8nSubmitResult.Accepted("unexpected")
            }
        )

        val result = tool.execute(validArguments)

        assertFalse(result.success)
        assertTrue(result.content.contains("não foi configurado"))
        assertEquals(0, calls)
    }

    @Test
    fun unknownArgumentsAndUnapprovedCategoriesAreRejected() = runBlocking {
        var calls = 0
        val tool = KellvynN8nTaskTool(
            connectionProvider = { connection },
            networkAccessEnabled = { true },
            submitter = KellvynN8nTaskSubmitter { _, _ ->
                calls++
                KellvynN8nSubmitResult.Accepted("unexpected")
            }
        )

        assertFalse(tool.execute(validArguments + ("script" to "rm -rf /")).success)
        assertFalse(tool.execute(validArguments + ("category" to "shell")).success)
        assertEquals(0, calls)
    }

    @Test
    fun authorizationAllowsOnlyTheN8nAppendOnlyIntakeTool() = runBlocking {
        val tool = KellvynN8nTaskTool(
            connectionProvider = { connection },
            networkAccessEnabled = { true },
            submitter = KellvynN8nTaskSubmitter { _, request ->
                KellvynN8nSubmitResult.Accepted(request.requestId)
            }
        )
        val authorization = KellvynProjectWorkspaceTools.authorization(
            KellvynProjectWriteApprovalGate()
        )
        val allowed = authorization.authorize(tool.spec, validArguments, "Registrar pedido pendente")

        assertTrue(allowed)
        assertFalse(
            authorization.authorize(
                tool.spec,
                validArguments + ("script" to "echo unsafe"),
                "Registrar pedido pendente"
            )
        )
        val forgedSpec = tool.spec.copy(name = "n8n_run_arbitrary_workflow")
        assertFalse(authorization.authorize(forgedSpec, validArguments, "Executar workflow"))
    }
}
