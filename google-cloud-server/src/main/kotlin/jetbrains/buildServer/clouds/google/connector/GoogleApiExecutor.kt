package jetbrains.buildServer.clouds.google.connector

import jetbrains.buildServer.serverSide.TeamCityProperties
import jetbrains.buildServer.util.NamedDaemonThreadFactory
import org.springframework.beans.factory.DisposableBean
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Threads for the Google API calls of all cloud profiles.
 *
 * By default each Google client creates its own pools, with a core size of 50 threads per CPU for
 * the calls, and never stops an idle thread. A server with many CPUs and profiles runs out of
 * threads that way, so all clients share these pools. The clients don't shut down an executor
 * passed to them, so closing a client leaves the pools running.
 */
class GoogleApiExecutor : DisposableBean {

    private val myPoolSize = TeamCityProperties.getInteger(POOL_SIZE_PROPERTY, DEFAULT_POOL_SIZE).coerceAtLeast(1)

    private val myCalls = ThreadPoolExecutor(myPoolSize, myPoolSize, IDLE_THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS,
            LinkedBlockingQueue(), NamedDaemonThreadFactory(CALLS_THREAD_NAME)).apply { allowCoreThreadTimeOut(true) }

    private val myBackground = ScheduledThreadPoolExecutor(BACKGROUND_POOL_SIZE, NamedDaemonThreadFactory(BACKGROUND_THREAD_NAME))
            .apply { removeOnCancelPolicy = true }

    /** Runs the HTTP requests, each of which blocks a thread until its response ends. */
    internal val calls: Executor get() = myCalls

    /**
     * Schedules retries, and a check that each client repeats every 10 seconds. It is not the pool of the
     * calls, because a repeated task starts a thread each time until a scheduled pool is full.
     */
    internal val background: ScheduledExecutorService get() = myBackground

    /** Calls that are already queued still complete, because their callers wait for the result. */
    override fun destroy() {
        myBackground.shutdown()
        myCalls.shutdown()
    }

    companion object {
        /** Internal property with the maximum number of simultaneous calls. A change applies after a server restart. */
        internal const val POOL_SIZE_PROPERTY = "teamcity.clouds.google.executor.poolSize"
        private const val DEFAULT_POOL_SIZE = 100
        private const val IDLE_THREAD_TIMEOUT_SECONDS = 30L
        private const val BACKGROUND_POOL_SIZE = 2
        internal const val CALLS_THREAD_NAME = "Google Cloud API calls"
        private const val BACKGROUND_THREAD_NAME = "Google Cloud API background"
    }
}
