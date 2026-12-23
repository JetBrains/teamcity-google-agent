package jetbrains.buildServer.clouds.google

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import jetbrains.buildServer.clouds.CloudException
import jetbrains.buildServer.clouds.CloudInstanceUserData
import jetbrains.buildServer.clouds.base.connector.AbstractInstance
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnectorImpl
import jetbrains.buildServer.clouds.google.connector.GoogleApiExecutor
import jetbrains.buildServer.clouds.google.utils.IdProvider
import kotlinx.coroutines.runBlocking
import org.testng.Assert.*
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Every Google API that the connector calls works with the libraries that the plugin bundles,
 * which leave out the gRPC transport of the Google Cloud libraries, and can be pointed at another
 * endpoint, such as an emulator, which gets no credentials.
 */
class GoogleApiCallsTest {

    private lateinit var server: HttpServer
    private lateinit var executor: GoogleApiExecutor
    private lateinit var connector: GoogleApiConnectorImpl
    private val requests = CopyOnWriteArrayList<String>()
    private val authorizations = CopyOnWriteArrayList<String>()
    @Volatile
    private var hostLookupNotFound = false
    @Volatile
    private var hostLookupEmpty = false

    private val endpoint get() = "http://127.0.0.1:${server.address.port}/"

    @BeforeMethod
    fun setUp() {
        requests.clear()
        authorizations.clear()
        hostLookupNotFound = false
        hostLookupEmpty = false
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { respond(it) }
        server.start()

        executor = GoogleApiExecutor()
        connector = GoogleApiConnectorImpl(executor, PROJECT, endpoint)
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

    @Test(timeOut = 60_000)
    fun callsEveryApi() {
        val image = image(GoogleCloudImageType.Image)
        val templateImage = image(GoogleCloudImageType.Template)
        try {
            val instance = GoogleCloudInstance(image, "a-1", ZONE).apply { startOperationId = "1" }
            runBlocking {
                connector.getImages(null)
                connector.getImageFamilies(null)
                connector.getTemplates()
                connector.getZones()
                connector.getMachineTypes(ZONE)
                connector.getNetworks()
                connector.getSubnets(REGION)
                connector.getDiskTypes(ZONE)
                connector.createImageInstance(instance, USER_DATA)
                connector.createTemplateInstance(GoogleCloudInstance(templateImage, "b-1", ZONE), USER_DATA)
                connector.startVm(instance)
                connector.stopVm(instance)
                connector.restartVm(instance)
                connector.deleteVm(instance)
            }
            assertEquals(connector.checkStartOperation(instance).size, 0)
            connector.fetchInstances<AbstractInstance>(mutableListOf(image))

            // The stub grants no permissions.
            val e = expectThrows(CloudException::class.java) { connector.test() }
            assertTrue(e.message!!.startsWith("Missing required permissions"), e.message)
        } finally {
            image.dispose()
            templateImage.dispose()
        }

        listOf(
                "GET /projects/$PROJECT/global/images",
                "GET /projects/$PROJECT/global/instanceTemplates",
                "GET /projects/$PROJECT/global/instanceTemplates/template",
                "GET /projects/$PROJECT/zones",
                "GET /projects/$PROJECT/zones/$ZONE/machineTypes",
                "GET /projects/$PROJECT/getXpnHost",
                "GET /projects/$PROJECT/global/networks",
                "GET /projects/$PROJECT/regions/$REGION/subnetworks",
                "GET /projects/$PROJECT/zones/$ZONE/diskTypes",
                "POST /projects/$PROJECT/zones/$ZONE/instances",
                "POST /projects/$PROJECT/zones/$ZONE/instances/a-1/start",
                "POST /projects/$PROJECT/zones/$ZONE/instances/a-1/stop",
                "POST /projects/$PROJECT/zones/$ZONE/instances/a-1/reset",
                "DELETE /projects/$PROJECT/zones/$ZONE/instances/a-1",
                "GET /projects/$PROJECT/zones/$ZONE/operations/1",
                "GET /projects/$PROJECT/aggregated/instances",
                "POST /projects/$PROJECT:testIamPermissions"
        ).forEach { expected ->
            assertTrue(requests.any { it.substringBefore(' ') == expected.substringBefore(' ') && it.endsWith(expected.substringAfter(' ')) },
                    "no request $expected in $requests")
        }
        assertEquals(authorizations, emptyList<String>(), "credentials sent to the endpoint")
    }

    @Test(timeOut = 30_000)
    fun endpointPropertyPointsTheApisElsewhereWithoutCredentials() {
        System.setProperty(GoogleApiConnectorImpl.ENDPOINT_PROPERTY, endpoint)
        try {
            // A connector as the plugin creates it, from a key whose tokens would also come from the stub.
            GoogleApiConnectorImpl(executor, serviceAccountKey(tokenUri = "${endpoint}token")).use { connector ->
                assertEquals(runBlocking { connector.getZones() }.keys, setOf("test-zone"))
            }
        } finally {
            System.clearProperty(GoogleApiConnectorImpl.ENDPOINT_PROPERTY)
        }

        assertEquals(requests, listOf("GET /compute/v1/projects/$PROJECT/zones"))
        assertEquals(authorizations, emptyList<String>(), "credentials sent to the endpoint")
    }

    @Test(timeOut = 30_000)
    fun missingSharedVpcHostProjectIsNone() {
        // Emulators answer the host project lookup with a 404, not with an empty project like Google.
        hostLookupNotFound = true

        assertEquals(runBlocking { connector.getNetworks() }.keys, setOf("default"))
        assertTrue(requests.any { it.endsWith("/getXpnHost") }, "no host project lookup in $requests")
    }

    @Test(timeOut = 30_000)
    fun emptySharedVpcHostProjectAnswerIsNone() {
        hostLookupEmpty = true

        assertEquals(runBlocking { connector.getNetworks() }.keys, setOf("default"))
        assertTrue(requests.any { it.endsWith("/getXpnHost") }, "no host project lookup in $requests")
    }

    private fun respond(exchange: HttpExchange) {
        try {
            val method = exchange.requestMethod
            val path = exchange.requestURI.path
            requests.add("$method $path")
            exchange.requestHeaders.getFirst("Authorization")?.let { authorizations.add(it) }
            when {
                path.endsWith(":testIamPermissions") -> send(exchange, "{}")
                path.endsWith("/getXpnHost") && hostLookupNotFound ->
                    send(exchange, """{"error": {"code": 404, "message": "No Shared VPC host"}}""", 404)
                path.endsWith("/getXpnHost") && hostLookupEmpty -> exchange.sendResponseHeaders(204, -1)
                method == "POST" || method == "DELETE" -> send(exchange, OPERATION)
                path.contains("/operations/") -> send(exchange, OPERATION)
                path.endsWith("/instanceTemplates/template") -> send(exchange, """{"name": "template", "properties": {}}""")
                path.endsWith("/global/networks") -> send(exchange, """{"items": [{"name": "default", "selfLink": "projects/$PROJECT/global/networks/default"}]}""")
                path.endsWith("/zones") -> send(exchange, """{"items": [{"name": "test-zone", "region": "regions/test-region"}]}""")
                else -> send(exchange, "{}")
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

    private fun serviceAccountKey(tokenUri: String): String {
        val privateKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
                Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(privateKey.encoded) +
                "\n-----END PRIVATE KEY-----\n"
        return JsonObject().apply {
            addProperty("type", "service_account")
            addProperty("project_id", PROJECT)
            addProperty("private_key_id", "key-id")
            addProperty("private_key", pem)
            addProperty("client_email", "agent@$PROJECT.iam.gserviceaccount.com")
            addProperty("client_id", "1")
            addProperty("token_uri", tokenUri)
        }.toString()
    }

    private fun image(type: GoogleCloudImageType) = GoogleCloudImage(GoogleCloudImageDetails(
            sourceId = type.name, imageType = type, sourceProject = null, sourceImage = "image",
            sourceImageFamily = null, instanceTemplate = "template", zone = ZONE, network = "default", subnet = null,
            subnetInput = null, machineType = "n1-standard-1", machineCores = null, machineMemory = null,
            maxInstances = 2, agentPoolId = null, profileId = "profile-id", diskType = null, diskSizeGb = null,
            metadata = null, serviceAccount = null, scopes = null), connector, object : IdProvider {
        override val nextId = 1
    })

    companion object {
        private const val PROJECT = "test-project"
        private const val ZONE = "us-central1-a"
        private const val REGION = "us-central1"
        private const val OPERATION = """{"name": "operation-1", "id": "1", "status": "DONE"}"""
        private val USER_DATA = CloudInstanceUserData("a-1", "auth", "http://teamcity", null, "profile-id", "profile", emptyMap())
    }
}
