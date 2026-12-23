

package jetbrains.buildServer.clouds.google

import jetbrains.buildServer.clouds.CloudClientParameters
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnector
import jetbrains.buildServer.clouds.google.utils.FileIdProvider
import java.io.File

/**
 * Google cloud client.
 */
class GoogleCloudClient(params: CloudClientParameters,
                        private val apiConnector: GoogleApiConnector,
                        imagesHolder: GoogleCloudImagesHolder,
                        private val googleIdxStorage: File,
                        private val onDispose: (GoogleCloudClient) -> Unit = {})
    : GoogleCloudClientBase<GoogleCloudInstance, GoogleCloudImage, GoogleCloudImageDetails>(params, apiConnector, imagesHolder) {

    override fun createImage(imageDetails: GoogleCloudImageDetails): GoogleCloudImage {
        val idProvider = FileIdProvider(File(googleIdxStorage, imageDetails.sourceId + ".idx"))
        return GoogleCloudImage(imageDetails, apiConnector, idProvider)
    }

    override fun dispose() {
        try {
            apiConnector.cancelUpdates()
            super.dispose()
            images.forEach { image ->
                image.dispose()
            }
        } finally {
            apiConnector.close()
            onDispose(this)
        }
    }
}
