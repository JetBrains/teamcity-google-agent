package jetbrains.buildServer.clouds.google

import com.sun.net.httpserver.HttpServer
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnectorImpl
import jetbrains.buildServer.clouds.google.connector.GoogleApiExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.testng.Assert.*
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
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
            val body = """{"items": [{"name": "zone", "region": "regions/region"}]}""".toByteArray()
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
    fun closingOneConnectorKeepsTheOthersWorking() = withExecutor(poolSize = 2) { executor ->
        connector(executor).use { other ->
            connector(executor).use { runBlocking { it.getZones() } }

            assertEquals(runBlocking { other.getZones() }.keys, setOf("zone"))
        }
    }

    @Test(timeOut = 30_000)
    fun idleThreadsStopWhileTheClientsAreOpen() = withExecutor(poolSize = 5) { executor ->
        val pool = executor.calls as ThreadPoolExecutor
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
}
