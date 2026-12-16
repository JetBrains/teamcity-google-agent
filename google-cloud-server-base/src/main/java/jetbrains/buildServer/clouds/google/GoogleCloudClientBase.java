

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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Google cloud client base.
 */
public abstract class GoogleCloudClientBase<G extends AbstractCloudInstance<T>, T extends AbstractCloudImage<G, D>, D extends CloudImageDetails>
  extends AbstractCloudClient<G, T, D> {

  private static final Logger LOG = Logger.getInstance(GoogleCloudClientBase.class.getName());
  private final GoogleCloudImagesHolder myImagesHolder;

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

  @NotNull
  @Override
  protected Collection<T> createImages(@NotNull Collection<D> imageDetails) {
    final String profileId = StringUtil.emptyIfNull(myParameters.getParameter("profileId"));
    final List<T> images = new ArrayList<>(imageDetails.size());
    final List<T> uncachedImages = new ArrayList<>();
    for (D details : imageDetails) {
      final T cloudImage = createImage(details);
      final T cachedImage = (T) myImagesHolder.findImage(profileId, details.getSourceId());
      if (cachedImage != null) {
        for (G instance : cachedImage.getInstances()) {
          cloudImage.addInstance(instance);
        }
      } else {
        uncachedImages.add(cloudImage);
      }
      images.add(cloudImage);
    }

    if (!uncachedImages.isEmpty()) {
      detectInstances(uncachedImages);
    }

    for (T image : images) {
      myImagesHolder.addImage(profileId, image);
    }
    return images;
  }

  /**
   * Every image of a profile lists the same instances, so the images share one listing, and one wait for it
   * when the cloud doesn't respond, instead of making TeamCity wait for each of them (TW-83415).
   * After a failure, the update task retries all of them right away.
   */
  private void detectInstances(@NotNull List<T> images) {
    try {
      final Map<T, Map<String, AbstractInstance>> realInstances = myApiConnector.fetchInstances(images);
      for (T image : images) {
        final Map<String, AbstractInstance> imageInstances = realInstances.get(image);
        image.detectNewInstances(imageInstances != null ? imageInstances : Collections.<String, AbstractInstance>emptyMap());
      }
    } catch (CheckedCloudException e) {
      LOG.warnAndDebugDetails("Failed to get instances for profile " + myParameters.getProfileDescription() + ": " + e.getMessage(), e);
      final TypedCloudErrorInfo error = TypedCloudErrorInfo.fromException(e);
      for (T image : images) {
        image.updateErrors(error);
      }
    }
  }

  protected abstract T createImage(@NotNull D imageDetails);
}