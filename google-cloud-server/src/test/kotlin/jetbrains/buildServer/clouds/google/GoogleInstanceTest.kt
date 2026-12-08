package jetbrains.buildServer.clouds.google

import com.google.cloud.compute.v1.Instance
import com.google.cloud.compute.v1.Items
import com.google.cloud.compute.v1.Metadata
import com.google.cloud.compute.v1.NetworkInterface
import jetbrains.buildServer.clouds.google.connector.GoogleInstance
import org.testng.Assert.assertEquals
import org.testng.Assert.assertNull
import org.testng.annotations.Test
import java.time.OffsetDateTime
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class GoogleInstanceTest {

    @Test
    fun startDateIsParsedWithItsOffset() {
        assertEquals(instance("2026-12-08T10:00:00.123-08:00").startDate!!.time, 1796752800123L)
    }

    /** Fields that Google leaves out come back as empty strings, which must read as absent. */
    @Test
    fun absentFieldsAreNull() {
        val instance = GoogleInstance(instanceBuilder(null)
                .addNetworkInterfaces(NetworkInterface.getDefaultInstance()).build(), "zone")

        assertNull(instance.ipAddress)
        assertNull(instance.startDate)
    }

    @Test(timeOut = 60_000)
    fun startDatesAreParsedCorrectlyFromManyThreads() {
        // The update tasks of all cloud profiles read start dates at the same time.
        // A different date, time and offset for each thread, so that mixed-up parses show.
        val timestamps = (0 until 8).map { i ->
            val timestamp = "2026-12-0${i + 1}T1$i:0$i:0$i.00$i+0$i:00"
            timestamp to OffsetDateTime.parse(timestamp).toInstant().toEpochMilli()
        }
        val executor = Executors.newFixedThreadPool(timestamps.size)
        try {
            val results = executor.invokeAll(timestamps.map { (timestamp, expected) ->
                Callable {
                    val instance = instance(timestamp)
                    repeat(2_000) {
                        val actual = try {
                            instance.startDate?.time
                        } catch (e: Exception) {
                            throw AssertionError("failed to parse $timestamp", e)
                        }
                        assertEquals(actual, expected, "start date of $timestamp")
                    }
                }
            })
            results.forEach { it.get() }
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(10, TimeUnit.SECONDS)
        }
    }

    private fun instance(creationTimestamp: String) = GoogleInstance(instanceBuilder(creationTimestamp).build(), "zone")

    // Instances listed from Google always carry the metadata of the plugin.
    private fun instanceBuilder(creationTimestamp: String?) = Instance.newBuilder()
            .setName("a")
            .setMetadata(Metadata.newBuilder()
                    .addItems(Items.newBuilder().setKey(GoogleConstants.TAG_SOURCE).setValue("image").build())
                    .build())
            .apply { creationTimestamp?.let { setCreationTimestamp(it) } }
}
