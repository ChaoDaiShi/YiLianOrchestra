package com.yilian.orchestra

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AccountAuthorizationTest {
    @Test
    fun requestUsesTheLatestCredentialFromTheCoordinator() {
        val cached = Session("user", "Account", "old-token", sessionId = "session")
        val active = cached.copy(token = "renewed-token")
        server(200) { endpoint ->
            val api = GoalApi(endpoint, credential = { active })
            assertEquals("Bearer renewed-token", runBlocking { api.fabricGet(cached, "/workflow-runs") })
        }
    }

    @Test
    fun invalidFormalSessionClearsTheRejectedCredentialAndPreservesTrialForUpgrade() {
        val trial = Session("user", "Account", "trial-token")
        val formal = trial.copy(token = "formal-token", sessionId = "session")
        server(401) { endpoint ->
            var rejected: Session? = null
            val api = GoalApi(endpoint, unauthorized = { rejected = it })
            assertThrows(SignInRequired::class.java) {
                runBlocking { api.fabricGet(trial, "/workflow-runs") }
            }
            assertNull(rejected)
            assertThrows(SessionExpired::class.java) {
                runBlocking { api.fabricGet(formal, "/workflow-runs") }
            }
            assertEquals(formal, rejected)
        }
    }

    private fun server(status: Int, check: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/workflow-runs") { exchange ->
            val token = exchange.requestHeaders.getFirst("Authorization").orEmpty()
            val response = if (status == 200) token.toByteArray(Charsets.UTF_8) else byteArrayOf()
            exchange.sendResponseHeaders(status, if (response.isEmpty()) -1 else response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            check("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }
}
