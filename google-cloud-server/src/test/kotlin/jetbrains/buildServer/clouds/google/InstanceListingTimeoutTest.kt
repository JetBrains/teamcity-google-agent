package jetbrains.buildServer.clouds.google

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import jetbrains.buildServer.clouds.CloudClientParameters
import jetbrains.buildServer.clouds.CloudImageParameters
import jetbrains.buildServer.clouds.base.connector.AbstractInstance
import jetbrains.buildServer.clouds.base.errors.CheckedCloudException
import jetbrains.buildServer.clouds.base.errors.TypedCloudErrorInfo
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnector
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnectorImpl
import jetbrains.buildServer.clouds.google.connector.GoogleApiExecutor
import org.testng.Assert.*
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * TW-83415: listing instances must not block TeamCity when Google doesn't complete its response,
 * and the profile must recover once Google responds again.
 */
class InstanceListingTimeoutTest {

    private enum class Mode { SILENT, ENDLESS, SLOW_PAGES, FORBIDDEN, OK }

    @Volatile
    private var mode = Mode.OK
    private lateinit var released: CountDownLatch
    private lateinit var server: HttpServer
    private lateinit var executor: GoogleApiExecutor
    private lateinit var connector: GoogleApiConnectorImpl

    @BeforeMethod
    fun setUp() {
        mode = Mode.OK
        released = CountDownLatch(1)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { respond(it) }
        server.start()

        System.setProperty(GoogleApiConnectorImpl.LIST_INSTANCES_TIMEOUT_PROPERTY, TIMEOUT_MS.toString())
        executor = GoogleApiExecutor()
        connector = GoogleApiConnectorImpl(executor, PROJECT, "http://127.0.0.1:${server.address.port}/")
        connector.setServerId(SERVER_ID)
        connector.setProfileId(PROFILE_ID)
        // Creates the SDK client, so that its startup cost doesn't count against the deadlines below.
        connector.fetchInstances<AbstractInstance>(mutableListOf<GoogleCloudImage>())
    }

    @AfterMethod
    fun tearDown() {
        released.countDown()
        connector.close()
        executor.destroy()
        server.stop(0)
        (server.executor as ExecutorService).shutdown()
        System.clearProperty(GoogleApiConnectorImpl.LIST_INSTANCES_TIMEOUT_PROPERTY)
    }

    @Test(timeOut = 30_000)
    fun givesUpWhenGoogleNeverResponds() = assertGivesUpAtDeadline(Mode.SILENT)

    @Test(timeOut = 30_000)
    fun givesUpWhenTheResponseNeverEnds() = assertGivesUpAtDeadline(Mode.ENDLESS)

    @Test(timeOut = 30_000)
    fun oneDeadlineCoversAllPages() = assertGivesUpAtDeadline(Mode.SLOW_PAGES)

    @Test(timeOut = 30_000)
    fun reportsHttpErrorsWithoutWaiting() {
        assertTrue(expectFailure(Mode.FORBIDDEN) < TIMEOUT_MS)
    }

    @Test(timeOut = 30_000)
    fun recoversAfterResponsesThatNeverEnd() {
        // The timed-out calls still read their responses, each in a thread of the shared pool.
        repeat(5) { expectFailure(Mode.ENDLESS) }
        mode = Mode.OK
        connector.fetchInstances<AbstractInstance>(mutableListOf<GoogleCloudImage>())
    }

    @Test(timeOut = 30_000)
    fun profileRecoversOnceGoogleResponds() {
        // The update task first validates each image through other Google APIs, which this stub doesn't serve.
        val listingOnly = object : GoogleApiConnector by connector {
            override fun checkImage(image: GoogleCloudImage) = emptyArray<TypedCloudErrorInfo>()
        }
        val idxDir = Files.createTempDirectory("googleIdx").toFile()
        val client = GoogleCloudClient(Parameters, listingOnly, GoogleCloudImagesHolder(), idxDir)
        try {
            mode = Mode.SILENT
            val elapsedMs = measureMs { client.populateImagesData(listOf(image("a"), image("b"), image("c")), 50, 50) }

            assertTrue(elapsedMs < 2 * TIMEOUT_MS, "waited once per profile, not once per image: ${elapsedMs}ms")
            assertNull(client.errorInfo, "the client works, only its images report the failure")
            assertEquals(client.images.size, 3)
            client.images.forEach { assertNotNull(it.errorInfo) }

            // While the update task keeps failing to list, the profile shows why,
            // and nothing may start while the running instances are unknown.
            val image = client.findImageById("a")!!
            waitUntil("the update task to report the failure") { client.errorInfo != null }
            assertFalse(client.canStartNewInstance(image))

            mode = Mode.OK
            waitUntil("the profile to recover, with one of two instances running") {
                image.findInstanceById("a-1") != null && client.errorInfo == null && image.errorInfo == null &&
                        client.canStartNewInstance(image)
            }
        } finally {
            client.dispose()
            idxDir.deleteRecursively()
        }
    }

    @Test(timeOut = 30_000)
    fun clientCreationListsInstancesOnce() {
        // A listing that succeeds just before the deadline must not be repeated for each image either.
        val creatingThread = Thread.currentThread()
        val creationListings = AtomicInteger()
        val countingListings = object : GoogleApiConnector by connector {
            override fun checkImage(image: GoogleCloudImage) = emptyArray<TypedCloudErrorInfo>()

            override fun <R : AbstractInstance?> fetchInstances(images: MutableCollection<GoogleCloudImage>): MutableMap<GoogleCloudImage, MutableMap<String, R>> {
                if (Thread.currentThread() === creatingThread) creationListings.incrementAndGet()
                return connector.fetchInstances(images)
            }

            override fun <R : AbstractInstance?> fetchInstances(image: GoogleCloudImage): MutableMap<String, R> {
                if (Thread.currentThread() === creatingThread) creationListings.incrementAndGet()
                return connector.fetchInstances(image)
            }
        }
        val idxDir = Files.createTempDirectory("googleIdx").toFile()
        val client = GoogleCloudClient(Parameters, countingListings, GoogleCloudImagesHolder(), idxDir)
        try {
            client.populateImagesData(listOf(image("a"), image("b"), image("c")), 60_000, 60_000)

            assertEquals(creationListings.get(), 1)
            assertNotNull(client.findImageById("a")!!.findInstanceById("a-1"))
            client.images.forEach { assertNull(it.errorInfo) }
            assertTrue(client.findImageById("b")!!.instances.isEmpty())
        } finally {
            client.dispose()
            idxDir.deleteRecursively()
        }
    }

    private fun assertGivesUpAtDeadline(mode: Mode) {
        val elapsedMs = expectFailure(mode)
        assertTrue(elapsedMs >= TIMEOUT_MS && elapsedMs < TIMEOUT_MS + 2000, "gave up after ${elapsedMs}ms")
    }

    private fun expectFailure(mode: Mode): Long {
        this.mode = mode
        return measureMs {
            try {
                connector.fetchInstances<AbstractInstance>(mutableListOf<GoogleCloudImage>())
                fail("expected a CheckedCloudException")
            } catch (expected: CheckedCloudException) {
            }
        }
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    private fun respond(exchange: HttpExchange) {
        try {
            when (mode) {
                Mode.SILENT -> released.await()
                Mode.ENDLESS -> {
                    exchange.sendResponseHeaders(200, 0)
                    while (!released.await(100, TimeUnit.MILLISECONDS)) {
                        exchange.responseBody.write(' '.code)
                        exchange.responseBody.flush()
                    }
                }
                Mode.SLOW_PAGES -> {
                    // Each page alone fits in the deadline, both together don't.
                    Thread.sleep(TIMEOUT_MS * 6 / 10)
                    val lastPage = exchange.requestURI.query.orEmpty().contains("pageToken=")
                    send(exchange, if (lastPage) """{"items": {}}""" else """{"nextPageToken": "next"}""")
                }
                Mode.FORBIDDEN -> send(exchange, """{"error": {"code": 403, "message": "Required 'compute.instances.list' permission"}}""", 403)
                Mode.OK -> send(exchange, INSTANCES)
            }
        } catch (ignored: IOException) {
            // the client gave up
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

    private fun measureMs(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    }

    private fun image(id: String) = GoogleCloudImageDetails(
            sourceId = id, imageType = GoogleCloudImageType.Image, sourceProject = null, sourceImage = "image",
            sourceImageFamily = null, instanceTemplate = null, zone = ZONE, network = "default", subnet = null,
            subnetInput = null, machineType = "n1-standard-1", machineCores = null, machineMemory = null,
            maxInstances = 2, agentPoolId = null, profileId = PROFILE_ID, diskType = null, diskSizeGb = null,
            metadata = null, serviceAccount = null, scopes = null)

    private object Parameters : CloudClientParameters() {
        override fun getParameter(name: String) = if (name == "profileId") PROFILE_ID else null
        override fun listParameterNames() = emptyList<String>()
        override fun getCloudImages() = emptyList<CloudImageParameters>()
        override fun getParameters() = emptyMap<String, String>()
        override fun getProfileId() = PROFILE_ID
        override fun getProfileDescription() = "test profile"
    }

    companion object {
        private const val TIMEOUT_MS = 1000L
        private const val PROJECT = "test-project"
        private const val SERVER_ID = "server-id"
        private const val PROFILE_ID = "profile-id"
        private const val ZONE = "us-central1-a"

        private val INSTANCES = """
            {"items": {"zones/$ZONE": {"instances": [{
              "name": "a-1",
              "zone": "https://www.googleapis.com/compute/v1/projects/$PROJECT/zones/$ZONE",
              "status": "RUNNING",
              "creationTimestamp": "2026-12-03T10:00:00.000-08:00",
              "metadata": {"items": [
                {"key": "${GoogleConstants.TAG_SERVER}", "value": "$SERVER_ID"},
                {"key": "${GoogleConstants.TAG_PROFILE}", "value": "$PROFILE_ID"},
                {"key": "${GoogleConstants.TAG_SOURCE}", "value": "a"},
                {"key": "${GoogleConstants.TAG_DATA}", "value": "data"}
              ]}
            }]}}}
        """.trimIndent()
    }
}
