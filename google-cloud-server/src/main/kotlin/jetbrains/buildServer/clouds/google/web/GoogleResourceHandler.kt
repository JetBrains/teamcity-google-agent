

package jetbrains.buildServer.clouds.google.web

import jetbrains.buildServer.clouds.google.GoogleConstants
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnector
import jetbrains.buildServer.clouds.google.connector.GoogleApiConnectorImpl
import jetbrains.buildServer.clouds.google.connector.GoogleApiExecutor
import jetbrains.buildServer.clouds.google.utils.PluginPropertiesUtil
import jetbrains.buildServer.controllers.BasePropertiesBean
import org.jdom.Content

/**
 * Google resource handler.
 */
internal abstract class GoogleResourceHandler(private val myApiExecutor: GoogleApiExecutor) : ResourceHandler {
    override suspend fun handle(parameters: Map<String, String>): Content {
        val propsBean = BasePropertiesBean(null)
        PluginPropertiesUtil.bindPropertiesFromRequest(parameters, propsBean, true)

        return createConnector(propsBean.properties).use { handle(it, parameters) }
    }

    protected open fun createConnector(props: Map<String, String>): GoogleApiConnector {
        val credentialsType = props[GoogleConstants.CREDENTIALS_TYPE]
        return if (credentialsType != GoogleConstants.CREDENTIALS_ENVIRONMENT) {
            val accessKey = props[GoogleConstants.ACCESS_KEY]!!
            GoogleApiConnectorImpl(myApiExecutor, accessKey)
        } else {
            GoogleApiConnectorImpl(myApiExecutor)
        }
    }

    protected abstract suspend fun handle(connector: GoogleApiConnector, parameters: Map<String, String>): Content
}
