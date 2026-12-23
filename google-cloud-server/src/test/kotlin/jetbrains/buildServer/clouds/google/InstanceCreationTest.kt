package jetbrains.buildServer.clouds.google

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import jetbrains.buildServer.clouds.CloudInstanceUserData
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnectorImpl
import jetbrains.buildServer.clouds.google.connector.GoogleApiExecutor
import jetbrains.buildServer.clouds.google.utils.IdProvider
import kotlinx.coroutines.runBlocking
import org.testng.Assert.*
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import java.net.InetSocketAddress
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** The instance that the plugin asks Google to create from an image. */
class InstanceCreationTest {

    private lateinit var server: HttpServer
    private lateinit var executor: GoogleApiExecutor
    private lateinit var connector: GoogleApiConnectorImpl
    private val inserted = CopyOnWriteArrayList<JsonObject>()

    @BeforeMethod
    fun setUp() {
        inserted.clear()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { respond(it) }
        server.start()

        executor = GoogleApiExecutor()
        connector = GoogleApiConnectorImpl(executor, PROJECT, "http://127.0.0.1:${server.address.port}/")
        connector.setServerId("server-id")
        connector.setProfileId("profile-id")
    }

    @AfterMethod
    fun tearDown() {
        connector.close()
        executor.destroy()
        server.stop(0)
        (server.executor as ExecutorService).shutdown()
    }

    @Test(timeOut = 30_000)
    fun usesTheNetworkOfTheImage() {
        val networkInterface = networkInterface(createInstance(details(network = "custom")))

        assertEquals(networkInterface.get("network")?.asString, CUSTOM_NETWORK)
        assertNull(networkInterface.get("subnetwork"))
    }

    @Test(timeOut = 30_000)
    fun usesTheNetworkNameWhenItIsNotListed() {
        val networkInterface = networkInterface(createInstance(details(network = "unlisted")))

        assertEndsWith(networkInterface.get("network")?.asString, "projects/$PROJECT/global/networks/unlisted")
    }

    @Test(timeOut = 30_000)
    fun bootsFromTheImageFamily() {
        val instance = createInstance(details(GoogleCloudImageType.ImageFamily))

        assertEndsWith(sourceImage(instance), "projects/$PROJECT/global/images/family/family")
    }

    @Test(timeOut = 30_000)
    fun bootsFromTheImageWhenTheImageTypeIsNotSaved() {
        // Images saved without a type are started as images, see GoogleCloudImageDetails.type.
        val instance = createInstance(details(imageType = null))

        assertEndsWith(sourceImage(instance), "projects/$PROJECT/global/images/image")
    }

    private fun createInstance(details: GoogleCloudImageDetails): JsonObject {
        val image = GoogleCloudImage(details, connector, object : IdProvider {
            override val nextId = 1
        })
        try {
            val userData = CloudInstanceUserData("a-1", "auth", "http://teamcity", null, "profile-id", "profile", emptyMap())
            runBlocking { connector.createImageInstance(GoogleCloudInstance(image, "a-1", ZONE), userData) }
        } finally {
            image.dispose()
        }

        assertEquals(inserted.size, 1)
        return inserted[0]
    }

    private fun networkInterface(instance: JsonObject): JsonObject {
        val interfaces = instance.getAsJsonArray("networkInterfaces")
        assertEquals(interfaces.size(), 1)
        return interfaces[0].asJsonObject
    }

    private fun sourceImage(instance: JsonObject): String? {
        val disks = instance.getAsJsonArray("disks")
        assertEquals(disks.size(), 1)
        return disks[0].asJsonObject.getAsJsonObject("initializeParams")?.get("sourceImage")?.asString
    }

    private fun assertEndsWith(actual: String?, suffix: String) {
        assertNotNull(actual)
        assertTrue(actual!!.endsWith(suffix), "expected [$actual] to end with [$suffix]")
    }

    private fun respond(exchange: HttpExchange) {
        try {
            val path = exchange.requestURI.path
            when {
                // No Shared VPC host project: an empty project, whose name reads as empty.
                path.endsWith("/getXpnHost") -> send(exchange, "{}")
                path.endsWith("/global/networks") -> send(exchange, NETWORKS)
                exchange.requestMethod == "POST" && path.endsWith("/zones/$ZONE/instances") -> {
                    val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
                    inserted.add(JsonParser.parseString(body).asJsonObject)
                    send(exchange, """{"name": "operation-1", "id": "1", "status": "RUNNING"}""")
                }
                else -> send(exchange, """{"error": {"code": 404, "message": "Unexpected ${exchange.requestMethod} $path"}}""", 404)
            }
        } finally {
            exchange.close()
        }
    }

    private fun send(exchange: HttpExchange, json: String, status: Int = 200) {
        val bytes = json.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    private fun details(imageType: GoogleCloudImageType? = GoogleCloudImageType.Image, network: String = "default") = GoogleCloudImageDetails(
            sourceId = "a", imageType = imageType, sourceProject = null, sourceImage = "image",
            sourceImageFamily = "family", instanceTemplate = null, zone = ZONE, network = network, subnet = null,
            subnetInput = null, machineType = "n1-standard-1", machineCores = null, machineMemory = null,
            maxInstances = 2, agentPoolId = null, profileId = "profile-id", diskType = null, diskSizeGb = null,
            metadata = null, serviceAccount = null, scopes = null)

    companion object {
        private const val PROJECT = "test-project"
        private const val ZONE = "us-central1-a"
        private const val CUSTOM_NETWORK = "https://www.googleapis.com/compute/v1/projects/$PROJECT/global/networks/custom"

        private val NETWORKS = """
            {"items": [
              {"name": "default", "selfLink": "https://www.googleapis.com/compute/v1/projects/$PROJECT/global/networks/default"},
              {"name": "custom", "selfLink": "$CUSTOM_NETWORK"}
            ]}
        """.trimIndent()
    }
}
