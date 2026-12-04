

package jetbrains.buildServer.clouds.google;

import com.intellij.openapi.diagnostic.Logger;
import jetbrains.buildServer.clouds.CloudClientParameters;
import jetbrains.buildServer.clouds.base.AbstractCloudClient;
import jetbrains.buildServer.clouds.base.AbstractCloudImage;
import jetbrains.buildServer.clouds.base.AbstractCloudInstance;
import jetbrains.buildServer.clouds.base.beans.CloudImageDetails;
import jetbrains.buildServer.clouds.base.connector.AbstractInstance;
import jetbrains.buildServer.clouds.base.connector.CloudApiConnector;
import jetbrains.buildServer.clouds.base.errors.CheckedCloudException;
import jetbrains.buildServer.clouds.base.errors.TypedCloudErrorInfo;
import jetbrains.buildServer.clouds.base.tasks.UpdateInstancesTask;
import jetbrains.buildServer.serverSide.AgentDescription;
import jetbrains.buildServer.util.StringUtil;
import jetbrains.buildServer.version.ServerVersionHolder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * Google cloud client base.
 */
public abstract class GoogleCloudClientBase<G extends AbstractCloudInstance<T>, T extends AbstractCloudImage<G, D>, D extends CloudImageDetails>
  extends AbstractCloudClient<G, T, D> {

  private static final Logger LOG = Logger.getInstance(GoogleCloudClientBase.class.getName());
  private final GoogleCloudImagesHolder myImagesHolder;
  // Every image of a profile lists the same instances, so once that fails while the client is created,
  // the remaining images reuse the error instead of making TeamCity wait again (TW-83415).
  // The update task retries all of them right after.
  private CheckedCloudException myFetchInstancesError;

  public GoogleCloudClientBase(@NotNull final CloudClientParameters params,
                               @NotNull final CloudApiConnector<T, G> apiConnector,
                               @NotNull final GoogleCloudImagesHolder imagesHolder) {
    super(params, apiConnector);
    myImagesHolder = imagesHolder;
  }

  @Override
  protected UpdateInstancesTask<G, T, ?> createUpdateInstancesTask() {
    return new UpdateInstancesTask<>(myApiConnector, this);
  }

  @Override
  public boolean isInitialized() {
    return true;
  }

  @Nullable
  @Override
  public G findInstanceByAgent(@NotNull final AgentDescription agent) {
    String instanceName = getInstanceName(agent);
    if (instanceName == null) {
      return null;
    }

    for (T image : myImageMap.values()) {
      final G instanceById = image.findInstanceById(instanceName);
      if (instanceById != null) {
        return instanceById;
      }
    }

    return null;
  }

  @Nullable
  private static String getInstanceName(@NotNull AgentDescription agent) {
    int major = ServerVersionHolder.getVersion().getDisplayVersionMajor();
    int minor = ServerVersionHolder.getVersion().getDisplayVersionMinor();
    if (major > 2024 || major == 2024 && minor == 12) {
      // the getAvailableParameterValue method was added in 2024.12
      return agent.getAvailableParameterValue(GoogleAgentProperties.INSTANCE_NAME);
    }

    return agent.getAvailableParameters().get(GoogleAgentProperties.INSTANCE_NAME);
  }

  @Nullable
  public String generateAgentName(@NotNull final AgentDescription agent) {
    final String instanceName = getInstanceName(agent);
    LOG.debug("Reported google instance name: " + instanceName);
    return instanceName;
  }

  @Override
  protected T checkAndCreateImage(@NotNull D imageDetails) {
    final String profileId = StringUtil.emptyIfNull(myParameters.getParameter("profileId"));
    final String sourceId = imageDetails.getSourceId();
    final T cloudImage = createImage(imageDetails);

    // Try to find existing images
    final T image = (T) myImagesHolder.findImage(profileId, sourceId);
    if (image != null) {
      for (G instance : image.getInstances()) {
        cloudImage.addInstance(instance);
      }
    } else if (myFetchInstancesError != null) {
      cloudImage.updateErrors(TypedCloudErrorInfo.fromException(myFetchInstancesError));
    } else {
      try {
        final Map<String, AbstractInstance> realInstances = myApiConnector.fetchInstances(cloudImage);
        cloudImage.detectNewInstances(realInstances);
      } catch (CheckedCloudException e) {
        myFetchInstancesError = e;
        final String message = String.format("Failed to get instances for image %s: %s", sourceId, e.getMessage());
        LOG.warnAndDebugDetails(message, e);
        cloudImage.updateErrors(TypedCloudErrorInfo.fromException(e));
      }
    }

    myImagesHolder.addImage(profileId, cloudImage);

    return cloudImage;
  }

  protected abstract T createImage(@NotNull D imageDetails);
}