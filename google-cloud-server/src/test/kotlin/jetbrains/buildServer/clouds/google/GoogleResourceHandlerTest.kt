package jetbrains.buildServer.clouds.google

import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import com.sun.net.httpserver.HttpServer
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnector
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnectorImpl
import jetbrains.buildServer.clouds.google.web.GoogleResourceHandler
import kotlinx.coroutines.runBlocking
import org.jdom.Element
import org.testng.Assert.*
import org.testng.annotations.Test
import java.net.InetSocketAddress
import java.util.Date

class GoogleResourceHandlerTest {
    @Test(timeOut = 15_000)
    fun closesClientsAfterSuccessfulLookup() = checkCleanup(null)

    @Test(timeOut = 15_000)
    fun closesClientsAfterFailedLookup() = checkCleanup(IllegalStateException("Failed to handle zones"))

    private fun checkCleanup(failure: Exception?) = runBlocking<Unit> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val json = """{"items":[{"name":"test-zone","region":"https://compute.googleapis.com/compute/v1/projects/test-project/regions/test-region"}]}"""
            val body = json.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val credentials = GoogleCredentials.create(AccessToken("token", Date(Long.MAX_VALUE)))
            GoogleApiConnectorImpl(credentials, "test-project", "http://127.0.0.1:${server.address.port}/", 5_000).use { connector ->
                val existingThreads = gaxThreads()
                var lookupThreads = emptySet<Thread>()
                val response = Element("zones")
                val handler = object : GoogleResourceHandler() {
                    override fun createConnector(props: Map<String, String>) = connector

                    override suspend fun handle(connector: GoogleApiConnector, parameters: Map<String, String>): Element {
                        assertEquals(connector.getZones().keys, setOf("test-zone"))
                        lookupThreads = gaxThreads() - existingThreads
                        assertFalse(lookupThreads.isEmpty(), "The lookup must start GAX threads")
                        failure?.let { throw it }
                        return response
                    }
                }

                val result = runCatching { handler.handle(emptyMap()) }
                if (failure == null) {
                    assertSame(result.getOrThrow(), response)
                } else {
                    assertSame(result.exceptionOrNull(), failure)
                }

                lookupThreads.forEach { thread ->
                    thread.join(1_000)
                    assertFalse(thread.isAlive, "The handler left thread ${thread.name} running")
                }
            }
        } finally {
            server.stop(0)
        }
    }

    private fun gaxThreads() = Thread.getAllStackTraces().keys.filter { it.name.startsWith("Gax-") }.toSet()
}
