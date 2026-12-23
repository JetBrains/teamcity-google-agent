

package jetbrains.buildServer.clouds.google.connector

import com.google.cloud.compute.v1.Operation
import jetbrains.buildServer.clouds.CloudInstanceUserData
import jetbrains.buildServer.clouds.base.connector.CloudApiConnector
import jetbrains.buildServer.clouds.google.GoogleCloudImage
import jetbrains.buildServer.clouds.google.GoogleCloudInstance
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Google API connector.
 */
interface GoogleApiConnector : CloudApiConnector<GoogleCloudImage, GoogleCloudInstance>, AutoCloseable {
    /** For the coroutines that call this connector. */
    val dispatcher: CoroutineDispatcher

    /**
     * Cancels the calls that block a thread, which the task that updates the instances makes, and fails later ones.
     * Otherwise disposing a cloud client waits for that task, which Google may not answer.
     */
    fun cancelUpdates()

    suspend fun createImageInstance(instance: GoogleCloudInstance, userData: CloudInstanceUserData): Operation

    suspend fun createTemplateInstance(instance: GoogleCloudInstance, userData: CloudInstanceUserData): Operation

    suspend fun deleteVm(instance: GoogleCloudInstance)

    suspend fun restartVm(instance: GoogleCloudInstance)

    suspend fun startVm(instance: GoogleCloudInstance)

    suspend fun stopVm(instance: GoogleCloudInstance)

    suspend fun getImages(project: String?): Map<String, String>

    suspend fun getImageFamilies(project: String?): List<String>

    suspend fun getTemplates(): Map<String, String>

    suspend fun getZones(): Map<String, List<String>>

    suspend fun getMachineTypes(zone: String): Map<String, String>

    suspend fun getNetworks(): Map<String, String>

    suspend fun getSubnets(region: String): Map<String, List<String>>

    suspend fun getDiskTypes(zone: String): Map<String, String>
}
