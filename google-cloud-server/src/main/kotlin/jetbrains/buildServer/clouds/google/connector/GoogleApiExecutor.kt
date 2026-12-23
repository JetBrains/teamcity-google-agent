package jetbrains.buildServer.clouds.google.connector

import com.intellij.openapi.diagnostic.Logger
import jetbrains.buildServer.serverSide.TeamCityProperties
import jetbrains.buildServer.util.NamedDaemonThreadFactory
import jetbrains.buildServer.util.executors.ExecutorsFactory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import org.springframework.beans.factory.DisposableBean
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionHandler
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

    // Not the factory's pool with a minimum and a maximum size: when calls come in at the same time,
    // it can queue one behind a call that Google doesn't answer instead of starting another thread.
    private val myCallsPool = newPool(CALLS_THREAD_NAME, readPoolSize()) as ThreadPoolExecutor

    // The clients keep the executor they get, so the size is checked on each call rather than when a client is created.
    private val myCalls = Executor { task ->
        updatePoolSize()
        myCallsPool.execute(task)
    }

    private val myCoroutines = newPool(COROUTINES_THREAD_NAME, COROUTINES_POOL_SIZE).also {
        // A coroutine that is cancelled during an unload still has to end. Without a pool to run in,
        // it would move to the threads of the coroutine library, which keep running.
        if (it is ThreadPoolExecutor) {
            it.rejectedExecutionHandler = RejectedExecutionHandler { task, _ -> task.run() }
        }
    }

    // Not the factory's scheduled pool: it wraps the tasks, so removeOnCancelPolicy has no effect there,
    // and the cancelled task of a closed client stays in the queue until its next run.
    private val myBackground = ScheduledThreadPoolExecutor(BACKGROUND_POOL_SIZE, NamedDaemonThreadFactory(BACKGROUND_THREAD_NAME))
            .apply { removeOnCancelPolicy = true }

    /**
     * Runs the HTTP requests, each of which blocks a thread until its response ends.
     * The number of threads follows [POOL_SIZE_PROPERTY] while the server runs.
     */
    internal val calls: Executor get() = myCalls

    /** The pool behind [calls]. */
    internal val callsPool: ThreadPoolExecutor get() = myCallsPool

    /**
     * Schedules retries, and a check that each client repeats every 10 seconds. It is not the pool of the
     * calls, because a repeated task starts a thread each time until a scheduled pool is full.
     */
    internal val background: ScheduledExecutorService get() = myBackground

    /**
     * Runs the coroutines that start and stop instances, which must not block a thread. It replaces
     * Dispatchers.Default, whose threads never stop and so keep an unloaded plugin in memory.
     */
    internal val coroutines: CoroutineDispatcher = myCoroutines.asCoroutineDispatcher()

    /**
     * Called when TeamCity unloads the plugin or stops, because it closes the Spring context of the plugin.
     * The cloud clients are disposed before that. PluginLifecycleListener.beforePluginUnloaded comes too early,
     * while the clients still make calls.
     *
     * Calls that are already queued still complete, because their callers wait for the result.
     */
    override fun destroy() {
        myBackground.shutdown()
        myCallsPool.shutdown()
        myCoroutines.shutdown()
    }

    /**
     * Applies a changed [POOL_SIZE_PROPERTY]. When the pool grows, queued calls start at once. When it shrinks,
     * the extra threads stop after their current call. Until then, threads that already wait for a call can still take one,
     * so calls that come in during the change can briefly exceed the new limit.
     */
    private fun updatePoolSize() {
        val size = readPoolSize()
        if (size == myCallsPool.maximumPoolSize) return
        val previous: Int
        synchronized(myCallsPool) {
            previous = myCallsPool.maximumPoolSize
            if (size == previous) return
            // The core size may never exceed the maximum size, so the order depends on the direction.
            if (size > previous) {
                myCallsPool.maximumPoolSize = size
                myCallsPool.corePoolSize = size
            } else {
                myCallsPool.corePoolSize = size
                myCallsPool.maximumPoolSize = size
            }
        }
        LOG.info("Changed the maximum number of simultaneous Google Cloud API calls from $previous to $size")
    }

    private fun readPoolSize() = TeamCityProperties.getInteger(POOL_SIZE_PROPERTY, DEFAULT_POOL_SIZE).coerceAtLeast(1)

    private fun newPool(threadName: String, size: Int) = ExecutorsFactory.newFixedDaemonExecutor(threadName, size).also {
        // The factory keeps idle threads.
        if (it is ThreadPoolExecutor) {
            it.setKeepAliveTime(IDLE_THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            it.allowCoreThreadTimeOut(true)
        }
    }

    companion object {
        private val LOG = Logger.getInstance(GoogleApiExecutor::class.java.name)

        /** Internal property with the maximum number of simultaneous calls. A change applies to the next call. */
        internal const val POOL_SIZE_PROPERTY = "teamcity.clouds.google.executor.poolSize"
        private const val DEFAULT_POOL_SIZE = 100
        private const val IDLE_THREAD_TIMEOUT_SECONDS = 30L
        private const val BACKGROUND_POOL_SIZE = 2
        private const val COROUTINES_POOL_SIZE = 4
        internal const val CALLS_THREAD_NAME = "Google Cloud API calls"
        private const val BACKGROUND_THREAD_NAME = "Google Cloud API background"
        private const val COROUTINES_THREAD_NAME = "Google Cloud coroutines"
    }
}
