package jetbrains.buildServer.clouds.google

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import jetbrains.buildServer.clouds.CloudClientParameters
import jetbrains.buildServer.clouds.CloudException
import jetbrains.buildServer.clouds.CloudImageParameters
import jetbrains.buildServer.clouds.CloudInstanceUserData
import jetbrains.buildServer.clouds.CloudRegistrar
import jetbrains.buildServer.clouds.CloudState
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnectorImpl
import jetbrains.buildServer.clouds.google.connector.GoogleApiExecutor
import jetbrains.buildServer.serverSide.ServerPaths
import jetbrains.buildServer.serverSide.ServerSettings
import jetbrains.buildServer.web.openapi.PluginDescriptor
import org.testng.Assert.*
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * TeamCity can unload the plugin without a restart. Nothing of the plugin may keep running after that,
 * even if TeamCity didn't dispose a cloud client or Google doesn't answer.
 */
class PluginUnloadTest {

    private lateinit var server: HttpServer
    private lateinit var executor: GoogleApiExecutor
    private lateinit var factory: GoogleCloudClientFactory
    private lateinit var dataDir: File
    private lateinit var existingThreads: Set<Thread>
    private lateinit var googleAnswers: CountDownLatch
    private val requests = CopyOnWriteArrayList<String>()

    @BeforeMethod
    fun setUp() {
        requests.clear()
        googleAnswers = CountDownLatch(1)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { Thread(it, "stub").apply { isDaemon = true } }
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            requests.add(path)
            try {
                // The update task checks the images first, and doesn't get an answer.
                if (path.endsWith("/global/images")) googleAnswers.await()
                val body = "{}".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.write(body)
            } catch (ignored: IOException) {
                // the client gave up
            } finally {
                exchange.close()
            }
        }
        server.start()
        System.setProperty(GoogleApiConnectorImpl.ENDPOINT_PROPERTY, "http://127.0.0.1:${server.address.port}/")

        existingThreads = Thread.getAllStackTraces().keys
        dataDir = Files.createTempDirectory("googleUnload").toFile()
        executor = GoogleApiExecutor()
        factory = GoogleCloudClientFactory(stub<CloudRegistrar>(), ServerPaths(dataDir), stub<PluginDescriptor>(),
                stub<ServerSettings>(), GoogleCloudImagesHolder(), executor)
    }

    @AfterMethod
    fun tearDown() {
        googleAnswers.countDown()
        factory.destroy()
        executor.destroy()
        System.clearProperty(GoogleApiConnectorImpl.ENDPOINT_PROPERTY)
        server.stop(0)
        (server.executor as ExecutorService).shutdown()
        dataDir.deleteRecursively()
    }

    @Test(timeOut = 60_000)
    fun nothingRunsAfterAnUnload() {
        val clients = listOf("a", "b").map { factory.createNewClient(stub<CloudState>(), Parameters(it)) }
        // Starts an instance in a coroutine.
        clients.first().let { it.startNewInstance(it.images.first(), USER_DATA) }
        waitUntil("the update tasks to wait for Google") { requests.count { it.endsWith("/global/images") } == 2 }
        waitUntil("the instance to start") { requests.any { it.endsWith("/instances") && !it.contains("/aggregated/") } }

        // Spring destroys the beans in this order, because the factory uses the executor.
        val start = System.nanoTime()
        factory.destroy()
        executor.destroy()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue(elapsedMs < 5_000, "waited ${elapsedMs}ms for Google")

        // Java can't interrupt a thread that reads a response.
        googleAnswers.countDown()
        waitUntil("the threads to stop") { newThreads().isEmpty() }
    }

    @Test(timeOut = 60_000)
    fun disposingAClientDoesNotWaitForGoogle() {
        val client = factory.createNewClient(stub<CloudState>(), Parameters("a"))
        waitUntil("the update task to wait for Google") { requests.any { it.endsWith("/global/images") } }

        val start = System.nanoTime()
        client.dispose()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

        assertTrue(elapsedMs < 5_000, "waited ${elapsedMs}ms for Google")
    }

    @Test(timeOut = 30_000)
    fun noClientsAreCreatedAfterAnUnload() {
        factory.destroy()

        assertThrows(CloudException::class.java) { factory.createNewClient(stub<CloudState>(), Parameters("a")) }
        waitUntil("the threads of the rejected client to stop") { newThreads().isEmpty() }
    }

    // TestNG calls setUp in another thread than the test.
    private fun newThreads() = (Thread.getAllStackTraces().keys - existingThreads - Thread.currentThread()).map { it.name }
            .filter { it != "stub" && it !in JVM_WIDE_THREADS }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting for $what, new threads: ${newThreads()}, requests: $requests")
            Thread.sleep(20)
        }
    }

    /** The plugin only passes these on or reads texts from them. */
    private inline fun <reified T> stub(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
        if (method.returnType == String::class.java) "test" else null
    } as T

    private class Parameters(private val id: String) : CloudClientParameters() {
        private val values = mapOf(GoogleConstants.ACCESS_KEY to KEY, CloudImageParameters.SOURCE_IMAGES_JSON to
                """[{"source-id": "$id", "imageType": "Image", "sourceImage": "image", "zone": "us-central1-a", "network": "default",
                    "machineType": "n1-standard-1", "maxInstances": 1, "profileId": "$id"}]""")

        override fun getParameter(name: String) = values[name]
        override fun listParameterNames() = values.keys
        override fun getCloudImages() = emptyList<CloudImageParameters>()
        override fun getParameters() = values
        override fun getProfileId() = id
        override fun getProfileDescription() = "test profile $id"
    }

    companion object {
        // The timers for idle HTTP connections and for coroutine timeouts, which stop on their own.
        private val JVM_WIDE_THREADS = setOf("Keep-Alive-Timer", "kotlinx.coroutines.DefaultExecutor")
        private val USER_DATA = CloudInstanceUserData("a-1", "auth", "http://teamcity", null, "a", "profile", emptyMap())

        // Not used to log in, because the endpoint property is set.
        private val KEY = JsonObject().apply {
            val privateKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
            addProperty("type", "service_account")
            addProperty("project_id", "test-project")
            addProperty("private_key_id", "key-id")
            addProperty("private_key", "-----BEGIN PRIVATE KEY-----\n" +
                    Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(privateKey.encoded) + "\n-----END PRIVATE KEY-----\n")
            addProperty("client_email", "agent@test-project.iam.gserviceaccount.com")
            addProperty("client_id", "1")
        }.toString()
    }
}
