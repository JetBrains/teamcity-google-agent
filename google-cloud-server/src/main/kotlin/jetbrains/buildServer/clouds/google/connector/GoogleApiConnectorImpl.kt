

package jetbrains.buildServer.clouds.google.connector

import com.google.api.client.googleapis.util.Utils
import com.google.api.client.json.GenericJson
import com.google.api.gax.core.BackgroundResource
import com.google.api.gax.core.CredentialsProvider
import com.google.api.gax.core.FixedCredentialsProvider
import com.google.api.gax.core.FixedExecutorProvider
import com.google.api.gax.core.NoCredentialsProvider
import com.google.api.gax.httpjson.HttpJsonCallContext
import com.google.api.gax.httpjson.RestSerializationException
import com.google.api.gax.rpc.ApiException
import com.google.api.gax.rpc.CancelledException
import com.google.api.gax.rpc.ClientSettings
import com.google.api.gax.rpc.NotFoundException
import com.google.api.gax.rpc.PermissionDeniedException
import com.google.api.gax.rpc.StatusCode
import com.google.auth.oauth2.GoogleCredentials
import com.google.cloud.NoCredentials
import com.google.cloud.ServiceOptions
import com.google.cloud.compute.v1.*
import com.google.cloud.resourcemanager.ResourceManagerOptions
import com.intellij.openapi.diagnostic.Logger
import jetbrains.buildServer.clouds.CloudException
import jetbrains.buildServer.clouds.CloudInstanceUserData
import jetbrains.buildServer.clouds.base.connector.AbstractInstance
import jetbrains.buildServer.clouds.base.errors.CheckedCloudException
import jetbrains.buildServer.clouds.base.errors.TypedCloudErrorInfo
import jetbrains.buildServer.clouds.google.*
import jetbrains.buildServer.clouds.google.utils.AlphaNumericStringComparator
import jetbrains.buildServer.serverSide.TeamCityProperties
import jetbrains.buildServer.util.StringUtil
import kotlinx.coroutines.*
import java.time.Duration

class GoogleApiConnectorImpl : GoogleApiConnector {

    private val comparator = AlphaNumericStringComparator()
    private val myExecutor: GoogleApiExecutor
    private var myServerId: String? = null
    private var myProfileId: String? = null
    private val myCredentials: GoogleCredentials
    private var myProjectId: String? = null
    private var myAccessKey: String? = null
    // Another endpoint for all Google APIs, such as an emulator, which gets no credentials.
    private var myEndpoint: String? = endpointFromProperty()
    private val myClients = mutableListOf<BackgroundResource>()
    private var myClosed = false
    private val myUpdates = SupervisorJob()

    override val dispatcher: CoroutineDispatcher get() = myExecutor.coroutines

    constructor(executor: GoogleApiExecutor, accessKey: String) {
        myExecutor = executor
        myAccessKey = accessKey
        myCredentials = accessKey.trim().byteInputStream().use {
            val factory = Utils.getDefaultJsonFactory()
            val parser = factory.createJsonParser(it)
            val json = parser.parse(GenericJson::class.java)
            (json["project_id"] as String?)?.let { projectId ->
                myProjectId = projectId
            }

            it.reset()
            GoogleCredentials.fromStream(it)
        }
    }

    constructor(executor: GoogleApiExecutor) {
        myExecutor = executor
        myCredentials = GoogleCredentials.getApplicationDefault()
        myProjectId = ServiceOptions.getDefaultProjectId()
    }

    /** For tests: calls the Compute and Resource Manager APIs at [endpoint], like [ENDPOINT_PROPERTY]. */
    internal constructor(executor: GoogleApiExecutor, projectId: String, endpoint: String) {
        myExecutor = executor
        myCredentials = GoogleCredentials.newBuilder().build() // not used with an endpoint
        myProjectId = projectId
        myEndpoint = endpoint
    }

    override fun cancelUpdates() = myUpdates.cancel()

    override fun close() {
        cancelUpdates()
        val clients = synchronized(this) {
            myClosed = true
            myClients.toList().also { myClients.clear() }
        }
        clients.forEach { client ->
            try {
                // close() keeps the timeout thread of the client until the timeout of a call without an answer,
                // which is 10 minutes by default. Nobody waits for the calls any more.
                client.shutdownNow()
            } catch (e: Exception) {
                LOG.warn("Failed to close Google Cloud client", e)
            }
        }
    }

    override fun test() {
        val endpoint = myEndpoint
        val resourceManager = ResourceManagerOptions.newBuilder()
                .apply {
                    if (endpoint == null) setCredentials(myCredentials)
                    else setHost(endpoint).setCredentials(NoCredentials.getInstance())
                }
                .build()
                .service

        val missingPermissions = mutableListOf<String>()
        resourceManager.testPermissions(myProjectId, REQUIRED_PERMISSIONS).forEachIndexed { i, exists ->
            if (!exists) missingPermissions.add(REQUIRED_PERMISSIONS[i])
        }

        if (missingPermissions.isNotEmpty()) {
            throw CloudException(missingPermissions.joinToString(", ", "Missing required permissions: "))
        }
    }

    override suspend fun createImageInstance(instance: GoogleCloudInstance, userData: CloudInstanceUserData): Operation = coroutineScope {
        val details = instance.image.imageDetails
        val zone = details.zone

        val machineType = if (details.machineCustom) {
            "custom-${details.machineCores}-${details.machineMemory}${if (details.machineMemoryExt) "-ext" else ""}"
        } else details.machineType!!

        val metadata = mutableMapOf(
                GoogleConstants.TAG_SERVER to myServerId,
                GoogleConstants.TAG_DATA to userData.serialize(),
                GoogleConstants.TAG_PROFILE to myProfileId,
                GoogleConstants.TAG_SOURCE to details.sourceId
        ).apply {
            details.metadata?.let {
                if (it.isBlank()) {
                    return@let
                }
                val factory = Utils.getDefaultJsonFactory()
                val parser = factory.createJsonParser(it)
                val json = try {
                    parser.parse(GenericJson::class.java)
                } catch (e: Exception) {
                    LOG.warn("Invalid JSON metadata $it", e)
                    return@let
                }
                json.forEach { key, value ->
                    if (value is String) {
                        this[key] = value
                    } else {
                        LOG.warn("Invalid value for metadata key $key")
                    }
                }
            }
        }


        val instanceBootImageProject = if (details.sourceProject.isNullOrBlank()) myProjectId else details.sourceProject

        // The type that chose the image handler: an image saved without a type is an image.
        val instanceBootImage = when (details.type) {
            GoogleCloudImageType.Image -> "projects/$instanceBootImageProject/global/images/${details.sourceImage}"
            GoogleCloudImageType.ImageFamily -> "projects/$instanceBootImageProject/global/images/family/${details.sourceImageFamily}"
            GoogleCloudImageType.Template -> throw CloudException("Instances from an instance template are not created from an image")
        }

        LOG.info("Creating instance from ${details.type}, using source: $instanceBootImage")

        val networkId = details.network ?: "default"
        val network = findNetwork(networkId)
        val networkName = network?.selfLink ?: "projects/$myProjectId/global/networks/$networkId"

        val networkInterface = NetworkInterface.newBuilder()
            .setNetwork(networkName)
            .apply {
                if (details.subnetManually && !details.subnetInput.isNullOrBlank()) {
                    subnetwork = parseSubnetFromURL(details.subnetInput)
                } else if (!details.subnet.isNullOrBlank()) {
                    val region = zone.substring(0, zone.length - 2)
                    subnetwork = network?.subnetworksList?.find{ it.endsWith(details.subnet)} ?:
                            "projects/$myProjectId/regions/$region/subnetworks/${details.subnet}"
                }

                if (details.externalIP) {
                    addAccessConfigs(
                        AccessConfig.newBuilder()
                            .setName("external-nat")
                            .setType("ONE_TO_ONE_NAT")
                            .build()
                    )
                }
            }
            .build()

        val instanceInfo = getInstanceBuilder(instance)
                .setMachineType("projects/$myProjectId/zones/$zone/machineTypes/$machineType")
                .addDisks(AttachedDisk.newBuilder()
                        .setInitializeParams(AttachedDiskInitializeParams.newBuilder()
                                .setSourceImage(instanceBootImage)
                                .apply {
                                    if (!details.diskType.isNullOrBlank()) {
                                        diskType = "projects/$myProjectId/zones/$zone/diskTypes/${details.diskType}"
                                    }
                                }
                                .apply {
                                    if (!details.diskSizeGb.isNullOrBlank()) {
                                        diskSizeGb = details.diskSizeGb.trim().toLongOrNull()
                                            ?: throw CloudException("Invalid disk size \"${details.diskSizeGb}\": a whole number of GB is expected")
                                    }
                                }
                                .build())
                        .setBoot(true)
                        .setAutoDelete(true)
                        .setType("PERSISTENT")
                        .build())
                .addNetworkInterfaces(networkInterface)
                .setMetadata(getMetadata(metadata))
                .apply {
                    if (!details.serviceAccount.isNullOrBlank()) {
                        val scopes = StringUtil.split(details.scopes
                                ?: "https://www.googleapis.com/auth/cloud-platform")
                        addServiceAccounts(ServiceAccount.newBuilder()
                                .setEmail(details.serviceAccount)
                                .addAllScopes(scopes)
                                .build())
                    }
                }
                .build()

        instanceClient.insertCallable().futureCall(InsertInstanceRequest.newBuilder()
                .setProject(myProjectId)
                .setZone(zone)
                .setInstanceResource(instanceInfo)
                .build())
                .await()
    }

    override suspend fun createTemplateInstance(instance: GoogleCloudInstance, userData: CloudInstanceUserData): Operation = coroutineScope {
        val details = instance.image.imageDetails
        val zone = details.zone

        LOG.info("Fetching Google Instance Template")
        val instanceTemplateBuilder = getInstanceTemplate(instance).toBuilder()
        LOG.info("Google Instance Template properties captured from GCP")
        val instanceTemplateMetadataBuilder = instanceTemplateBuilder
                .getProperties()
                .toBuilder()
                .getMetadata()
                .toBuilder()
                .addAllItems(getMetadata(mutableMapOf(
                        GoogleConstants.TAG_SERVER to myServerId,
                        GoogleConstants.TAG_DATA to userData.serialize(),
                        GoogleConstants.TAG_PROFILE to myProfileId,
                        GoogleConstants.TAG_SOURCE to details.sourceId
                ))?.getItemsList())

        LOG.info("Creating an instance builder from merged metadata")
        val instanceInfo = getInstanceBuilder(instance, true)
                .setMetadata(instanceTemplateMetadataBuilder.build())
                .build()

        LOG.info("Creating instance from Instance Template: ${instanceTemplateBuilder.getName()}")
        instanceClient.insertCallable().futureCall(InsertInstanceRequest.newBuilder()
                .setSourceInstanceTemplate("projects/$myProjectId/global/instanceTemplates/${details.instanceTemplate}")
                .setProject(myProjectId)
                .setZone(zone)
                .setInstanceResource(instanceInfo)
                .build())
                .await()
    }

    private fun parseSubnetFromURL(subnetURL: String): String {
        // Subnet URL: projects/[project ID]/regions/[region]/subnetworks/[subnet]
        val (projectID, region, subnet) = subnetURL
            .split("/")
            .slice(1..5 step 2)

        return "projects/$projectID/regions/$region/subnetworks/$subnet"
    }

    private fun getInstanceBuilder(instance: GoogleCloudInstance, fromTemplate: Boolean): Instance.Builder {

        if (fromTemplate)
            return Instance.newBuilder()
                    .setName(instance.instanceId)

        return getInstanceBuilder(instance)
    }

    private fun getInstanceBuilder(instance: GoogleCloudInstance): Instance.Builder {
        return Instance.newBuilder()
                .setName(instance.instanceId)
                .setScheduling(Scheduling.newBuilder()
                        .setAutomaticRestart(false)
                        .setOnHostMaintenance("TERMINATE")
                        .setPreemptible(instance.image.imageDetails.preemptible)
                        .build())
    }

    private suspend fun getInstanceTemplate(instance: GoogleCloudInstance): InstanceTemplate {
        LOG.info("getInstanceTemplate template name: ${instance.image.imageDetails.instanceTemplate}")
        LOG.info("getInstanceTemplate GCP project ID: $myProjectId")

        LOG.info("GCP get Instance Template: projects/$myProjectId/global/instanceTemplates/${instance.image.imageDetails.instanceTemplate}")
        return instanceTemplateClient.getCallable()
                .futureCall(GetInstanceTemplateRequest.newBuilder()
                        .setProject(myProjectId)
                        .setInstanceTemplate(instance.image.imageDetails.instanceTemplate)
                        .build())
                .await()
    }

    private fun getMetadata(metadata: Map<String, String?>): Metadata? {
        return Metadata.newBuilder()
                .addAllItems(metadata.map {
                    Items.newBuilder()
                            .setKey(it.key)
                            .setValue(it.value.orEmpty())
                            .build()
                }).build()
    }

    override suspend fun startVm(instance: GoogleCloudInstance) = coroutineScope {
        instanceClient.startCallable()
                .futureCall(StartInstanceRequest.newBuilder()
                        .setProject(myProjectId)
                        .setZone(instance.zone)
                        .setInstance(instance.id)
                        .build())
                .await()
        Unit
    }

    override suspend fun restartVm(instance: GoogleCloudInstance) = coroutineScope {
        instanceClient.resetCallable()
                .futureCall(ResetInstanceRequest.newBuilder()
                        .setProject(myProjectId)
                        .setZone(instance.zone)
                        .setInstance(instance.id)
                        .build())
                .await()
        Unit
    }

    override suspend fun stopVm(instance: GoogleCloudInstance) = coroutineScope {
        instanceClient.stopCallable()
                .futureCall(StopInstanceRequest.newBuilder()
                        .setProject(myProjectId)
                        .setZone(instance.zone)
                        .setInstance(instance.id)
                        .build())
                .await()
        Unit
    }

    override suspend fun deleteVm(instance: GoogleCloudInstance) = coroutineScope {
        instanceClient.deleteCallable()
                .futureCall(DeleteInstanceRequest.newBuilder()
                        .setProject(myProjectId)
                        .setZone(instance.zone)
                        .setInstance(instance.id)
                        .build())
                .await()
        Unit
    }

    override fun checkImage(image: GoogleCloudImage) = runBlocking(myUpdates) {
        val errors = image.handler.checkImage(image)
        errors.map { TypedCloudErrorInfo.fromException(it) }.toTypedArray()
    }

    override fun checkInstance(instance: GoogleCloudInstance): Array<TypedCloudErrorInfo> = emptyArray()

    override fun checkStartOperation(instance: GoogleCloudInstance): Array<TypedCloudErrorInfo> = runBlocking(myUpdates) {
        if (instance.startOperationId == null || myProjectId == null) {
            return@runBlocking emptyArray()
        }

        val res = getOperation(instance.startOperationId!!, myProjectId!!, instance.zone) ?: return@runBlocking emptyArray()

        if (res.hasHttpErrorMessage() || res.hasHttpErrorStatusCode()) {
            res.error.errorsList.map { e ->
                TypedCloudErrorInfo(
                    res.operationType,
                    generalDescriptionFromError(e)
                )
            }.ifEmpty {
                listOf(TypedCloudErrorInfo("Failed to retrieve the errors, check Google Cloud Operations for more info"))
            }.toTypedArray()
        } else {
            emptyArray()
        }
    }

    override suspend fun getImages(project: String?) = coroutineScope {
        val projectName = if (project.isNullOrBlank()) myProjectId else project
        val images = imageClient.listPagedCallable()
                .futureCall(ListImagesRequest.newBuilder()
                        .setProject(projectName)
                        .build())
                .await()

        images.iterateAll()
                .map { it.name to formattedName(it.name, it.description) }
                .sortedWith(compareBy(comparator) { it.second })
                .associate { it.first to it.second }
    }

    override suspend fun getImageFamilies(project: String?) = coroutineScope {
        val projectName = if (project.isNullOrBlank()) myProjectId else project
        val images = imageClient.listPagedCallable()
                .futureCall(ListImagesRequest.newBuilder()
                        .setProject(projectName)
                        .build())
                .await()

        images.iterateAll()
                .map { it.family }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
    }

    override suspend fun getTemplates() = coroutineScope {
        val templates = instanceTemplateClient.listPagedCallable()
                .futureCall(ListInstanceTemplatesRequest.newBuilder()
                        .setProject(myProjectId)
                        .build())
                .await()

        templates.iterateAll()
                .map { it.name to formattedName(it.name, it.description) }
                .sortedWith(compareBy(comparator) { it.second })
                .associate { it.first to it.second }
    }

    override suspend fun getZones() = coroutineScope {
        val zones = zoneClient.listPagedCallable()
                .futureCall(ListZonesRequest.newBuilder()
                        .setProject(myProjectId)
                        .build())
                .await()

        zones.iterateAll()
                .map { zone ->
                    val region = zone.region.substringAfterLast('/')
                    zone.name to listOf(formattedName(zone.name, zone.description), region)
                }
                .sortedWith(compareBy(comparator) { it.second.first() })
                .associate { it.first to it.second }
    }

    override suspend fun getMachineTypes(zone: String) = coroutineScope {
        val machineTypes = machineTypeClient.listPagedCallable()
                .futureCall(ListMachineTypesRequest.newBuilder()
                        .setProject(myProjectId)
                        .setZone(zone)
                        .build())
                .await()

        machineTypes.iterateAll()
                .map { it.name to formattedName(it.name, it.description) }
                .sortedWith(compareBy(comparator) { it.second })
                .associate { it.first to it.second }
    }

    private suspend fun <T> withVpcProjects(block: suspend (String) -> List<T>): List<T> {
        val items = mutableListOf<T>()

        myProjectId?.let { items.addAll(block(it)) }
        getVpcHostProjects()?.name?.takeIf { it.isNotEmpty() }?.let { items.addAll(block(it)) }

        return items
    }

    private suspend fun getVpcHostProjects(): Project? {
        return try {
            projectClient.getXpnHostCallable().futureCall(
                GetXpnHostProjectRequest.newBuilder()
                    .setProject(myProjectId)
                    .build()
            ).await()
        } catch (e: ApiException) {
            // Google answers with an empty project when there is no Shared VPC host, emulators with a 404.
            // see: https://github.com/googleapis/google-cloud-java/issues/15641
            val noSharedVpcHost = e is NotFoundException || (e is CancelledException && e.cause?.cause is RestSerializationException)
            if (!noSharedVpcHost) throw e
            null
        }
    }

    override suspend fun getNetworks() = coroutineScope {
        withVpcProjects { getNetworksForProject(it) }
            .map { it.name to formattedName(it.name, it.description) }
            .sortedWith(compareBy(comparator) { it.second })
            .associate { it.first to it.second }
    }

    private suspend fun getNetworksForProject(project: String): List<Network> {
        try {
            val networks = networkClient.listPagedCallable()
                .futureCall(
                    ListNetworksRequest.newBuilder()
                        .setProject(project)
                        .build()
                )
                .await()

            return networks.iterateAll().toList()
        } catch (e: PermissionDeniedException) {
            if (e.statusCode.code == StatusCode.Code.PERMISSION_DENIED) {
                return emptyList()
            } else {
                throw RuntimeException(e.cause)
            }
        }
    }

    private suspend fun findNetwork(name: String): Network? = withVpcProjects { getNetworksForProject(it) }.find { it.name == name }

    override suspend fun getSubnets(region: String) = coroutineScope {
        withVpcProjects { getSubnetsForProject(it, region) }
            .map { subNetwork ->
                val network = subNetwork.network.substringAfterLast('/')
                subNetwork.name to listOf(formattedName(subNetwork.name, subNetwork.description), network)
            }
            .sortedWith(compareBy(comparator) { it.second.first() })
            .associate { it.first to it.second }
    }

    private suspend fun getSubnetsForProject(project: String?, region: String): List<Subnetwork> {
        try {
            val subNetworks = subNetworkClient.listPagedCallable()
                .futureCall(
                    ListSubnetworksRequest.newBuilder()
                        .setProject(project)
                        .setRegion(region)
                        .build()
                ).await()

            return subNetworks.iterateAll().toList()
        } catch (e: PermissionDeniedException) {
            if (e.statusCode.code == StatusCode.Code.PERMISSION_DENIED) {
                return emptyList()
            } else {
                throw RuntimeException(e.cause)
            }
        }
    }

    override suspend fun getDiskTypes(zone: String) = coroutineScope {
        val diskTypes = diskTypeClient.listPagedCallable()
                .futureCall(ListDiskTypesRequest.newBuilder()
                        .setProject(myProjectId)
                        .setZone(zone)
                        .build())
                .await()

        diskTypes.iterateAll()
                .map { it.name to formattedName(it.name, it.description) }
                .sortedWith(compareBy(comparator) { it.second })
                .associate { it.first to it.second }
    }

    override fun <R : AbstractInstance?> fetchInstances(image: GoogleCloudImage): MutableMap<String, R> {
        val instances = fetchInstances<R>(arrayListOf(image))
        return instances[image] as MutableMap<String, R>
    }

    override fun <R : AbstractInstance?> fetchInstances(images: MutableCollection<GoogleCloudImage>)
            : MutableMap<GoogleCloudImage, MutableMap<String, R>> {
        val map = mutableMapOf<String, MutableList<Instance>>()
        listInstances()
                .forEach {
                    val metadata = it.metadata.itemsList?.associateBy(
                            { items -> items.key },
                            { items -> items.value })
                            ?: emptyMap()

                    if (metadata[GoogleConstants.TAG_SERVER] != myServerId) return@forEach
                    if (metadata[GoogleConstants.TAG_PROFILE] != myProfileId) return@forEach
                    if (metadata[GoogleConstants.TAG_DATA].isNullOrEmpty()) return@forEach
                    metadata[GoogleConstants.TAG_SOURCE]?.let { sourceId ->
                        val list = map.getOrPut(sourceId) { mutableListOf() }
                        list.add(it)
                    }
                }

        val result = hashMapOf<GoogleCloudImage, MutableMap<String, R>>()

        for (image in images) {
            val instances = hashMapOf<String, R>()
            map[image.imageDetails.sourceId]?.let { foundInstances ->
                foundInstances.forEach {
                    val name = it.name
                    val zone = it.zone.substringAfterLast('/')
                    @Suppress("UNCHECKED_CAST")
                    instances[name] = GoogleInstance(it, zone) as R

                    if ("TERMINATED" == it.status) {
                        GlobalScope.launch(image.coroutineContext) {
                            try {
                                LOG.info("Removing terminated instance $name")
                                deleteVm(GoogleCloudInstance(image, it.name, zone))
                            } catch (e: Exception) {
                                LOG.infoAndDebugDetails("Failed to remove instance $name", e)
                            }
                        }
                    }
                }
            }
            result[image] = instances
        }

        return result
    }

    /**
     * Lists all instances, with one deadline for all pages, so that a request that never completes
     * cannot block TeamCity server startup (TW-83415). The SDK's own timeouts don't cover that.
     * The deadline comes from [LIST_INSTANCES_TIMEOUT_PROPERTY] on each call, so a changed value applies
     * to running profiles without recreating them.
     * Failures are reported as [CheckedCloudException], which callers handle and retry later.
     */
    private fun listInstances(): List<Instance> {
        val timeoutMillis = TeamCityProperties.getIntervalMilliseconds(LIST_INSTANCES_TIMEOUT_PROPERTY, DEFAULT_LIST_INSTANCES_TIMEOUT_MILLIS)
        val instances = try {
            val client = instanceClient
            // Google allows 10 minutes for a call by default. A call that Google doesn't answer keeps a thread
            // of the shared pool busy, so don't let it wait longer than the caller does.
            val callContext = HttpJsonCallContext.createDefault().withTimeoutDuration(Duration.ofMillis(timeoutMillis))
            runBlocking(myUpdates) {
                withTimeoutOrNull(timeoutMillis) {
                    val result = mutableListOf<Instance>()
                    var page = client.aggregatedListPagedCallable()
                            .futureCall(AggregatedListInstancesRequest.newBuilder()
                                    .setProject(myProjectId)
                                    .build(), callContext)
                            .await()
                            .page
                    while (true) {
                        page.values.flatMapTo(result) { it.value.instancesList.orEmpty() }
                        if (!page.hasNextPage()) break
                        page = page.nextPageAsync.await()
                    }
                    result
                }
            }
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            throw CheckedCloudException("Failed to list instances in Google Cloud: ${e.message}", e)
        }
        return instances ?: throw CheckedCloudException("Listing instances in Google Cloud took more than ${timeoutMillis / 1000} seconds")
    }

    private fun generalDescriptionFromError(err: Errors?): String {
        return if (err != null) {
            "${err.code}: ${err.message}"
        } else {
            "Error description unavailable"
        }
    }

    private suspend fun getOperation(operationId: String, projectId: String, zone: String): Operation? {
        return operationsClient.getCallable()
                .futureCall(GetZoneOperationRequest.newBuilder()
                        .setProject(projectId)
                        .setZone(zone)
                        .setOperation(operationId)
                        .build())
                .await()
    }

    fun setServerId(serverId: String?) {
        myServerId = serverId
    }

    fun setProfileId(profileId: String) {
        myProfileId = profileId
    }

    private fun <T : BackgroundResource> createClient(factory: () -> T): T = synchronized(this) {
        check(!myClosed) { "Google API connector is closed" }
        factory().also { myClients.add(it) }
    }

    private fun <T : BackgroundResource> lazyClient(factory: () -> T): Lazy<T> = lazy { createClient(factory) }

    private fun <S : ClientSettings<S>, B : ClientSettings.Builder<S, B>> configure(settings: ClientSettings.Builder<S, B>) {
        myEndpoint?.let { settings.endpoint = it }
        settings.transportChannelProvider = settings.transportChannelProvider.withExecutor(myExecutor.calls)
        settings.backgroundExecutorProvider = FixedExecutorProvider.create(myExecutor.background)
    }

    private val operationsClient: ZoneOperationsClient by lazyClient {
        ZoneOperationsClient.create(ZoneOperationsSettings.newBuilder()
            .setCredentialsProvider(getCredentialsProvider { ZonesSettings.getDefaultServiceScopes() })
            .apply { configure(this) }
            .build())
    }

    private val projectClient: ProjectsClient by lazyClient {
        ProjectsClient.create(ProjectsSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { ProjectsSettings.getDefaultServiceScopes() })
                .apply { configure(this) }
                .build())
    }

    private val instanceClient: InstancesClient by lazyClient {
        InstancesClient.create(InstancesSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { InstancesSettings.getDefaultServiceScopes() })
                .apply { configure(this) }
                .build())
    }

    private val imageClient: ImagesClient by lazyClient {
        ImagesClient.create(ImagesSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { ImagesSettings.getDefaultServiceScopes() })
                .apply { configure(this) }
                .build())
    }

    private val zoneClient: ZonesClient by lazyClient {
        ZonesClient.create(ZonesSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { ZonesSettings.getDefaultServiceScopes() })
                .apply { configure(this) }
                .build())
    }

    private val machineTypeClient: MachineTypesClient by lazyClient {
        MachineTypesClient.create(MachineTypesSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { MachineTypesSettings.getDefaultServiceScopes() })
                .apply { configure(this) }
                .build())
    }

    private val networkClient: NetworksClient by lazyClient {
        NetworksClient.create(NetworksSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { NetworksSettings.getDefaultServiceScopes() })
                .apply { configure(this) }
                .build())
    }

    private val subNetworkClient: SubnetworksClient by lazyClient {
        SubnetworksClient.create(SubnetworksSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { SubnetworksSettings.getDefaultServiceScopes() })
                .apply { configure(this) }
                .build())
    }

    private val diskTypeClient: DiskTypesClient by lazyClient {
        DiskTypesClient.create(DiskTypesSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { DiskTypesSettings.getDefaultServiceScopes() })
                .apply { configure(this) }
                .build())
    }

    private val instanceTemplateClient: InstanceTemplatesClient by lazyClient {
        InstanceTemplatesClient.create(InstanceTemplatesSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { InstanceTemplatesSettings.getDefaultServiceScopes() })
                .apply { configure(this) }
                .build())
    }

    private fun getCredentialsProvider(getScopes: () -> List<String>): CredentialsProvider {
        if (myEndpoint != null) return NoCredentialsProvider.create()
        val credentials = if (myCredentials.createScopedRequired()) {
            myCredentials.createScoped(getScopes())
        } else {
            myCredentials
        }
        return FixedCredentialsProvider.create(credentials)
    }

    companion object {
        private val LOG = Logger.getInstance(GoogleApiConnectorImpl::class.java.name)

        /**
         * Internal property with the deadline for listing all instances of a project, see [listInstances].
         * Accepts the `.seconds` and `.minutes` suffixes that [TeamCityProperties.getIntervalMilliseconds] supports.
         */
        internal const val LIST_INSTANCES_TIMEOUT_PROPERTY = "teamcity.clouds.google.listInstances.timeout"
        private const val DEFAULT_LIST_INSTANCES_TIMEOUT_MILLIS = 120_000L

        /**
         * Internal property, not documented on purpose, with another endpoint for all Google APIs,
         * such as an emulator to test the plugin against. The endpoint gets no credentials.
         */
        internal const val ENDPOINT_PROPERTY = "teamcity.google.api.endpoint"

        @Volatile
        private var myLoggedEndpoint: String? = null

        private fun endpointFromProperty(): String? {
            val endpoint = TeamCityProperties.getPropertyOrNull(ENDPOINT_PROPERTY)?.trim()?.ifEmpty { null }
            // Connectors are created for every settings page request, so only log a change.
            if (endpoint != null && endpoint != myLoggedEndpoint) {
                LOG.warn("Google Cloud APIs are called at $endpoint without credentials instead of Google, " +
                        "because the $ENDPOINT_PROPERTY internal property is set")
            }
            myLoggedEndpoint = endpoint
            return endpoint
        }

        val REQUIRED_PERMISSIONS = listOf(
                "compute.images.list",
                "compute.instances.create",
                "compute.instances.list",
                "compute.instances.setMetadata",
                "compute.machineTypes.list",
                "compute.diskTypes.list",
                "compute.networks.list",
                "compute.subnetworks.list",
                "compute.zones.list")

        private fun formattedName(name: String, description: String?): String {
            return if (description.isNullOrBlank())
                name
            else
                String.format("%s (%s)", name, description)
        }
    }
}
