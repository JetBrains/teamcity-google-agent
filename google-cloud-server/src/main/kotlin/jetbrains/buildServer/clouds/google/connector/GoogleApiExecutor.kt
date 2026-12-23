package jetbrains.buildServer.clouds.google.connector

import jetbrains.buildServer.serverSide.TeamCityProperties
import jetbrains.buildServer.util.NamedDaemonThreadFactory
import jetbrains.buildServer.util.executors.ExecutorsFactory
import org.springframework.beans.factory.DisposableBean
import java.util.concurrent.Executor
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

    // Not the factory's pool with a minimum and a maximum size: when calls come in at the same time,
    // it can queue one behind a call that Google doesn't answer instead of starting another thread.
    private val myCalls = ExecutorsFactory.newFixedDaemonExecutor(CALLS_THREAD_NAME, myPoolSize).also {
        // The factory keeps idle threads.
        if (it is ThreadPoolExecutor) {
            it.setKeepAliveTime(IDLE_THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            it.allowCoreThreadTimeOut(true)
        }
    }

    // Not the factory's scheduled pool: it wraps the tasks, so removeOnCancelPolicy has no effect there,
    // and the cancelled task of a closed client stays in the queue until its next run.
    private val myBackground = ScheduledThreadPoolExecutor(BACKGROUND_POOL_SIZE, NamedDaemonThreadFactory(BACKGROUND_THREAD_NAME))
            .apply { removeOnCancelPolicy = true }

    /** Runs the HTTP requests, each of which blocks a thread until its response ends. */
    internal val calls: Executor get() = myCalls

    /**
     * Schedules retries, and a check that each client repeats every 10 seconds. It is not the pool of the
     * calls, because a repeated task starts a thread each time until a scheduled pool is full.
     */
    internal val background: ScheduledExecutorService get() = myBackground

    /**
     * Called when TeamCity unloads the plugin or stops, because it closes the Spring context of the plugin.
     * It disposes the cloud clients before that. PluginLifecycleListener.beforePluginUnloaded comes too early,
     * while the clients still make calls.
     *
     * Calls that are already queued still complete, because their callers wait for the result.
     */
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
