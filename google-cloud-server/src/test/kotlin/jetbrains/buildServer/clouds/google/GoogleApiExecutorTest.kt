package jetbrains.buildServer.clouds.google

import com.sun.net.httpserver.HttpServer
import jetbrains.buildServer.clouds.base.connector.AbstractInstance
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnectorImpl
import jetbrains.buildServer.clouds.google.connector.GoogleApiExecutor
import jetbrains.buildServer.clouds.google.utils.IdProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.testng.Assert.*
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.beans.factory.xml.XmlBeanDefinitionReader
import org.springframework.core.io.ClassPathResource
import java.net.InetSocketAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Google clients of all profiles share one bounded pool. With their own pools, a server with
 * many CPUs and profiles got more than 100 000 idle threads and could no longer start new ones.
 */
class GoogleApiExecutorTest {

    private lateinit var server: HttpServer
    private val running = AtomicInteger()
    private val maxRunning = AtomicInteger()

    @BeforeMethod
    fun setUp() {
        running.set(0)
        maxRunning.set(0)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { Thread(it, "stub").apply { isDaemon = true } }
        server.createContext("/") { exchange ->
            maxRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            Thread.sleep(50)
            running.decrementAndGet()
            // The aggregated list has a map of items, and no instances are needed.
            val body = (if (exchange.requestURI.path.contains("/aggregated/")) "{}"
                    else """{"items": [{"name": "zone", "region": "regions/region"}]}""").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterMethod
    fun tearDown() {
        server.stop(0)
        (server.executor as ExecutorService).shutdown()
        System.clearProperty(GoogleApiExecutor.POOL_SIZE_PROPERTY)
    }

    @Test(timeOut = 30_000)
    fun clientsOfAllConnectorsShareTheThreads() = withExecutor(poolSize = 3) { executor ->
        val existingThreads = Thread.getAllStackTraces().keys
        val connectors = List(5) { connector(executor) }
        try {
            runBlocking(Dispatchers.IO) {
                connectors.flatMap { connector ->
                    List(4) { async { connector.getZones() } } + List(4) { async { connector.getDiskTypes("zone") } }
                }.awaitAll()
            }

            val newThreads = (Thread.getAllStackTraces().keys - existingThreads).map { it.name }
            assertEquals(newThreads.count { it.startsWith(GoogleApiExecutor.CALLS_THREAD_NAME) }, 3, "$newThreads")
            assertEquals(newThreads.filter { it.startsWith("Gax-") }, emptyList<String>())
            assertEquals(maxRunning.get(), 3, "calls running at the same time")
        } finally {
            connectors.forEach { it.close() }
        }
    }

    @Test(timeOut = 30_000)
    fun oneThreadIsEnoughForAllCalls() = withExecutor(poolSize = 1) { executor ->
        // No call may wait in the pool for another one, or a full pool would never recover.
        connector(executor).use { connector ->
            runBlocking(Dispatchers.IO) { List(10) { async { connector.getZones() } }.awaitAll() }
                    .forEach { assertEquals(it.keys, setOf("zone")) }
        }
    }

    @Test(timeOut = 30_000)
    fun changingThePropertyResizesThePoolOfOpenClients() = withExecutor(poolSize = 2) { executor ->
        connector(executor).use { connector ->
            fun callsAtTheSameTime(): Int {
                maxRunning.set(0)
                runBlocking(Dispatchers.IO) { List(10) { async { connector.getZones() } }.awaitAll() }
                return maxRunning.get()
            }
            assertEquals(callsAtTheSameTime(), 2)

            System.setProperty(GoogleApiExecutor.POOL_SIZE_PROPERTY, "5")
            assertEquals(callsAtTheSameTime(), 5)
            assertEquals(executor.callsPool.largestPoolSize, 5)

            System.setProperty(GoogleApiExecutor.POOL_SIZE_PROPERTY, "1")
            runBlocking { connector.getZones() }
            assertEquals(executor.callsPool.maximumPoolSize, 1)
            // A thread that already waits for a call can still take one while the pool shrinks, and stops after it.
            while (executor.callsPool.poolSize > 1) Thread.sleep(20)
            assertEquals(callsAtTheSameTime(), 1)
        }
    }

    @Test(timeOut = 30_000)
    fun closingOneConnectorKeepsTheOthersWorking() = withExecutor(poolSize = 2) { executor ->
        connector(executor).use { other ->
            connector(executor).use { runBlocking { it.getZones() } }

            assertEquals(runBlocking { other.getZones() }.keys, setOf("zone"))
        }
    }

    @Test(timeOut = 30_000)
    fun idleThreadsStopWhileTheClientsAreOpen() = withExecutor(poolSize = 5) { executor ->
        val pool = executor.callsPool
        pool.setKeepAliveTime(200, TimeUnit.MILLISECONDS)
        connector(executor).use { connector ->
            runBlocking(Dispatchers.IO) { List(5) { async { connector.getZones() } }.awaitAll() }
            assertEquals(pool.largestPoolSize, 5)

            while (pool.poolSize > 0) Thread.sleep(20)
        }
    }

    @Test(timeOut = 30_000)
    fun closingAConnectorRemovesItsBackgroundTasks() = withExecutor(poolSize = 1) { executor ->
        val queue = (executor.background as ScheduledThreadPoolExecutor).queue
        connector(executor).use { connector ->
            runBlocking { connector.getZones() }
            assertFalse(queue.isEmpty(), "the client has a repeated check")
        }
        assertEquals(queue.size, 0, "tasks left after closing the connector")
    }

    @Test(timeOut = 30_000)
    fun openConnectorsKeepOneThreadPerClientOutsideThePools() = withExecutor(poolSize = 3) { executor ->
        val existingThreads = Thread.getAllStackTraces().keys
        val connectors = List(3) { connector(executor) }
        try {
            connectors.forEach { callWithEveryClient(it) }

            // The Google library has a thread for the timeouts of each client, which can't be replaced.
            val threads = threadsOutsidePools(executor, existingThreads)
            assertTrue(threads.count <= connectors.size * CLIENTS_PER_CONNECTOR, "$threads")
        } finally {
            connectors.forEach { it.close() }
        }
    }

    @Test(timeOut = 30_000)
    fun closedConnectorsLeaveNoThreadsOutsideThePools() = withExecutor(poolSize = 3) { executor ->
        val existingThreads = Thread.getAllStackTraces().keys
        repeat(3) { connector(executor).use { callWithEveryClient(it) } }

        awaitNoThreadsOutsidePools(executor, existingThreads)
    }

    @Test(timeOut = 30_000)
    fun unloadingThePluginStopsTheThreads() {
        val existingThreads = Thread.getAllStackTraces().keys
        // The beans of the plugin as TeamCity loads them, but only the executor is created.
        val beans = DefaultListableBeanFactory()
        XmlBeanDefinitionReader(beans).loadBeanDefinitions(ClassPathResource("META-INF/build-server-plugin-teamcity-cloud-google.xml"))
        val executor = beans.getBean(GoogleApiExecutor::class.java)
        val pools = listOf(executor.callsPool, executor.background as ThreadPoolExecutor)
        try {
            connector(executor).use { runBlocking { it.getZones() } }
            // The repeated check of a client starts its thread only after 10 seconds.
            executor.background.submit {}.get()
            pools.forEach { assertTrue(it.poolSize > 0, "no threads to stop in $it") }

            // Closing the Spring context of the plugin does this.
            beans.destroySingletons()

            pools.forEach { assertTrue(it.awaitTermination(5, TimeUnit.SECONDS), "still running: $it") }
            awaitNoThreadsOutsidePools(executor, existingThreads)
        } finally {
            pools.forEach { it.shutdownNow() }
        }
    }

    private data class NewThreads(val count: Int, val allNames: List<String>)

    /** Counts all new threads, whatever their names, except those of the shared pools and of the test itself. */
    private fun threadsOutsidePools(executor: GoogleApiExecutor, existingThreads: Set<Thread>): NewThreads {
        val names = (Thread.getAllStackTraces().keys - existingThreads).map { it.name }
                .filter { it != "stub" && it !in JVM_WIDE_THREADS }
        val pooled = executor.callsPool.poolSize + (executor.background as ThreadPoolExecutor).poolSize
        return NewThreads(names.size - pooled, names.sorted())
    }

    private fun awaitNoThreadsOutsidePools(executor: GoogleApiExecutor, existingThreads: Set<Thread>) {
        // The threads stop shortly after their client is closed.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var threads = threadsOutsidePools(executor, existingThreads)
        while (threads.count != 0 && System.nanoTime() < deadline) {
            Thread.sleep(20)
            threads = threadsOutsidePools(executor, existingThreads)
        }
        assertEquals(threads.count, 0, "$threads")
    }

    /** The connector creates each of its clients on the first call. */
    private fun callWithEveryClient(connector: GoogleApiConnectorImpl) {
        runBlocking {
            connector.getImages(null)
            connector.getTemplates()
            connector.getZones()
            connector.getMachineTypes("zone")
            connector.getNetworks() // also looks up the host project
            connector.getSubnets("region")
            connector.getDiskTypes("zone")
        }
        connector.fetchInstances<AbstractInstance>(mutableListOf<GoogleCloudImage>())
        val image = image(connector)
        try {
            connector.checkStartOperation(GoogleCloudInstance(image, "a-1", "zone").apply { startOperationId = "1" })
        } finally {
            image.dispose()
        }
    }

    private fun image(connector: GoogleApiConnectorImpl) = GoogleCloudImage(GoogleCloudImageDetails(
            sourceId = "a", imageType = GoogleCloudImageType.Image, sourceProject = null, sourceImage = "image",
            sourceImageFamily = null, instanceTemplate = null, zone = "zone", network = "default", subnet = null,
            subnetInput = null, machineType = "n1-standard-1", machineCores = null, machineMemory = null,
            maxInstances = 1, agentPoolId = null, profileId = "profile-id", diskType = null, diskSizeGb = null,
            metadata = null, serviceAccount = null, scopes = null), connector, object : IdProvider {
        override val nextId = 1
    })

    private fun withExecutor(poolSize: Int, test: (GoogleApiExecutor) -> Unit) {
        System.setProperty(GoogleApiExecutor.POOL_SIZE_PROPERTY, poolSize.toString())
        val executor = GoogleApiExecutor()
        try {
            test(executor)
        } finally {
            executor.destroy()
        }
    }

    private fun connector(executor: GoogleApiExecutor) =
            GoogleApiConnectorImpl(executor, "test-project", "http://127.0.0.1:${server.address.port}/")

    companion object {
        private const val CLIENTS_PER_CONNECTOR = 10
        // The timers for idle HTTP connections and for coroutine timeouts: one thread each, however many clients there are.
        private val JVM_WIDE_THREADS = setOf("Keep-Alive-Timer", "kotlinx.coroutines.DefaultExecutor")
    }
}
