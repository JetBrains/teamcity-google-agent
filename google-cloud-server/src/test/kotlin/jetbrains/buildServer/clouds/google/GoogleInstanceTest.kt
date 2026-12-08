package jetbrains.buildServer.clouds.google

import com.google.cloud.compute.v1.Instance
import com.google.cloud.compute.v1.NetworkInterface
import jetbrains.buildServer.clouds.google.connector.GoogleInstance
import org.testng.Assert.assertNull
import org.testng.annotations.Test

/** Fields that Google leaves out come back as empty strings, which must read as absent. */
class GoogleInstanceTest {

    @Test
    fun absentFieldsAreNull() {
        val instance = GoogleInstance(Instance.newBuilder().setName("a")
                .addNetworkInterfaces(NetworkInterface.getDefaultInstance()).build(), "zone")

        assertNull(instance.ipAddress)
        assertNull(instance.startDate)
    }
}
