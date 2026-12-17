package jetbrains.buildServer.clouds.google

import com.google.auth.oauth2.AccessToken
import com.google.auth.oauth2.GoogleCredentials
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import jetbrains.buildServer.clouds.CloudException
import jetbrains.buildServer.clouds.CloudInstanceUserData
import jetbrains.buildServer.clouds.base.connector.AbstractInstance
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnectorImpl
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

/**
 * Every Google API that the connector calls works with the libraries that the plugin bundles,
 * which leave out the gRPC transport of the Google Cloud libraries.
 */
class GoogleApiCallsTest {

    private lateinit var server: HttpServer
    private lateinit var connector: GoogleApiConnectorImpl
    private val requests = CopyOnWriteArrayList<String>()

    @BeforeMethod
    fun setUp() {
        requests.clear()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { respond(it) }
        server.start()

        connector = GoogleApiConnectorImpl(
                GoogleCredentials.create(AccessToken("token", Date(Long.MAX_VALUE))),
                PROJECT, "http://127.0.0.1:${server.address.port}/")
        connector.setServerId("server-id")
        connector.setProfileId("profile-id")
    }

    @AfterMethod
    fun tearDown() {
        connector.close()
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
    }

    private fun respond(exchange: HttpExchange) {
        try {
            val method = exchange.requestMethod
            val path = exchange.requestURI.path
            requests.add("$method $path")
            when {
                path.endsWith(":testIamPermissions") -> send(exchange, "{}")
                method == "POST" || method == "DELETE" -> send(exchange, OPERATION)
                path.contains("/operations/") -> send(exchange, OPERATION)
                path.endsWith("/instanceTemplates/template") -> send(exchange, """{"name": "template", "properties": {}}""")
                else -> send(exchange, "{}")
            }
        } finally {
            exchange.close()
        }
    }

    private fun send(exchange: HttpExchange, json: String) {
        val bytes = json.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.write(bytes)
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
