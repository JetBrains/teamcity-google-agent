

package jetbrains.buildServer.clouds.google.connector

import com.google.api.client.googleapis.util.Utils
import com.google.api.client.json.GenericJson
import com.google.api.gax.core.CredentialsProvider
import com.google.api.gax.core.FixedCredentialsProvider
import com.google.api.gax.rpc.PermissionDeniedException
import com.google.api.gax.rpc.StatusCode
import com.google.auth.oauth2.GoogleCredentials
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

class GoogleApiConnectorImpl : GoogleApiConnector {

    private val comparator = AlphaNumericStringComparator()
    private var myServerId: String? = null
    private var myProfileId: String? = null
    private val myCredentials: GoogleCredentials
    private var myProjectId: String? = null
    private var myAccessKey: String? = null
    private var myEndpoint: String? = null
    private val myClients = mutableListOf<AutoCloseable>()
    private var myClosed = false

    constructor(accessKey: String) {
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

    constructor() {
        myCredentials = GoogleCredentials.getApplicationDefault()
        myProjectId = ServiceOptions.getDefaultProjectId()
    }

    /** For tests: calls the instance, zone, network and project APIs at [endpoint] instead of Google. */
    internal constructor(credentials: GoogleCredentials, projectId: String, endpoint: String) {
        myCredentials = credentials
        myProjectId = projectId
        myEndpoint = endpoint
    }

    override fun close() {
        val clients = synchronized(this) {
            myClosed = true
            myInstanceClient = null
            myClients.toList().also { myClients.clear() }
        }
        clients.forEach { client ->
            try {
                client.close()
            } catch (e: Exception) {
                LOG.warn("Failed to close Google Cloud client", e)
            }
        }
    }

    override fun test() {
        val resourceManager = ResourceManagerOptions.newBuilder()
                .setCredentials(myCredentials)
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
            GoogleCloudImageType.Image -> ProjectGlobalImageName.format(details.sourceImage, instanceBootImageProject)
            GoogleCloudImageType.ImageFamily -> ProjectGlobalImageFamilyName.format(details.sourceImageFamily, instanceBootImageProject)
            GoogleCloudImageType.Template -> throw CloudException("Instances from an instance template are not created from an image")
        }

        LOG.info("Creating instance from ${details.type}, using source: $instanceBootImage")

        val networkId = details.network ?: "default"
        val network = findNetwork(networkId)
        val networkName = network?.selfLink ?: ProjectGlobalNetworkName.format(networkId, myProjectId)

        val networkInterface = NetworkInterface.newBuilder()
            .setNetwork(networkName)
            .apply {
                if (details.subnetManually && !details.subnetInput.isNullOrBlank()) {
                    subnetwork = parseSubnetFromURL(details.subnetInput)
                } else if (!details.subnet.isNullOrBlank()) {
                    val region = zone.substring(0, zone.length - 2)
                    subnetwork = network?.subnetworksList?.find{ it.endsWith(details.subnet)} ?:
                            ProjectRegionSubnetworkName.format(myProjectId, region, details.subnet)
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
                .setMachineType(ProjectZoneMachineTypeName.format(machineType, myProjectId, zone))
                .addDisks(AttachedDisk.newBuilder()
                        .setInitializeParams(AttachedDiskInitializeParams.newBuilder()
                                .setSourceImage(instanceBootImage)
                                .apply {
                                    if (!details.diskType.isNullOrBlank()) {
                                        diskType = ProjectZoneDiskTypeName.format(details.diskType, myProjectId, zone)
                                    }
                                }
                                .apply {
                                    if (!details.diskSizeGb.isNullOrBlank()) {
                                        diskSizeGb = details.diskSizeGb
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

        instanceClient.insertInstanceCallable().futureCall(InsertInstanceHttpRequest.newBuilder()
                .setZone(ProjectZoneName.format(myProjectId, zone))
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
        instanceClient.insertInstanceCallable().futureCall(InsertInstanceHttpRequest.newBuilder()
                .setSourceInstanceTemplate(ProjectGlobalInstanceTemplateName.format(details.instanceTemplate, myProjectId))
                .setZone(ProjectZoneName.format(myProjectId, zone))
                .setInstanceResource(instanceInfo)
                .build())
                .await()
    }

    private fun parseSubnetFromURL(subnetURL: String): String {
        // Subnet URL: projects/[project ID]/regions/[region]/subnetworks/[subnet]
        val (projectID, region, subnet) = subnetURL
            .split("/")
            .slice(1..5 step 2)

        return ProjectRegionSubnetworkName.format(projectID, region, subnet)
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

    private fun getInstanceTemplate(instance: GoogleCloudInstance): InstanceTemplate {
        LOG.info("getInstanceTemplate template name: ${instance.image.imageDetails.instanceTemplate}")
        LOG.info("getInstanceTemplate GCP project ID: $myProjectId")
        val instanceTemplateName = ProjectGlobalInstanceTemplateName.format(
                instance.image.imageDetails.instanceTemplate,
                myProjectId
        )

        LOG.info("GCP get Instance Template: $instanceTemplateName")
        return instanceTemplateClient.getInstanceTemplate(instanceTemplateName.toString())
    }

    private fun getMetadata(metadata: Map<String, String?>): Metadata? {
        return Metadata.newBuilder()
                .addAllItems(metadata.map {
                    Items.newBuilder()
                            .setKey(it.key)
                            .setValue(it.value)
                            .build()
                }).build()
    }

    override suspend fun startVm(instance: GoogleCloudInstance) = coroutineScope {
        instanceClient.startInstanceCallable()
                .futureCall(StartInstanceHttpRequest.newBuilder()
                        .setInstance(getInstance(instance))
                        .build())
                .await()
        Unit
    }

    override suspend fun restartVm(instance: GoogleCloudInstance) = coroutineScope {
        instanceClient.resetInstanceCallable()
                .futureCall(ResetInstanceHttpRequest.newBuilder()
                        .setInstance(getInstance(instance))
                        .build())
                .await()
        Unit
    }

    override suspend fun stopVm(instance: GoogleCloudInstance) = coroutineScope {
        instanceClient.stopInstanceCallable()
                .futureCall(StopInstanceHttpRequest.newBuilder()
                        .setInstance(getInstance(instance))
                        .build())
                .await()
        Unit
    }

    override suspend fun deleteVm(instance: GoogleCloudInstance) = coroutineScope {
        instanceClient.deleteInstanceCallable()
                .futureCall(DeleteInstanceHttpRequest.newBuilder()
                        .setInstance(getInstance(instance))
                        .build())
                .await()
        Unit
    }

    private fun getInstance(instance: GoogleCloudInstance): String {
        return ProjectZoneInstanceName.format(instance.id, myProjectId, instance.zone)
    }

    override fun checkImage(image: GoogleCloudImage) = runBlocking {
        val errors = image.handler.checkImage(image)
        errors.map { TypedCloudErrorInfo.fromException(it) }.toTypedArray()
    }

    override fun checkInstance(instance: GoogleCloudInstance): Array<TypedCloudErrorInfo> = emptyArray()

    override fun checkStartOperation(instance: GoogleCloudInstance): Array<TypedCloudErrorInfo> = runBlocking {
        if (instance.startOperationId == null || myProjectId == null) {
            return@runBlocking emptyArray()
        }

        val res = getOperation(instance.startOperationId!!, myProjectId!!, instance.zone) ?: return@runBlocking emptyArray()

        if (res.httpErrorMessage != null || res.httpErrorStatusCode != null) {
            res.error?.errorsList?.map { e ->
                TypedCloudErrorInfo(
                    res.operationType,
                    generalDescriptionFromError(e)
                )
            }?.toTypedArray() ?: arrayOf(
                TypedCloudErrorInfo("Failed to retrieve the errors, check Google Cloud Operations for more info")
            )
        } else {
            emptyArray()
        }
    }

    override suspend fun getImages(project: String?) = coroutineScope {
        val projectName = if (project.isNullOrBlank()) myProjectId else project
        val images = imageClient.listImagesPagedCallable()
                .futureCall(ListImagesHttpRequest.newBuilder()
                        .setProject(ProjectName.format(projectName))
                        .build())
                .await()

        images.iterateAll()
                .map { it.name to formattedName(it.name, it.description) }
                .sortedWith(compareBy(comparator) { it.second })
                .associate { it.first to it.second }
    }

    override suspend fun getImageFamilies(project: String?) = coroutineScope {
        val projectName = if (project.isNullOrBlank()) myProjectId else project
        val images = imageClient.listImagesPagedCallable()
                .futureCall(ListImagesHttpRequest.newBuilder()
                        .setProject(ProjectName.format(projectName))
                        .build())
                .await()

        images.iterateAll()
                .filter { it.family != null }
                .map { it.family }
                .distinct()
                .sorted()
    }

    override suspend fun getTemplates() = coroutineScope {
        val templates = instanceTemplateClient.listInstanceTemplatesPagedCallable()
                .futureCall(ListInstanceTemplatesHttpRequest.newBuilder()
                        .setProject(ProjectName.format(myProjectId))
                        .build())
                .await()

        templates.iterateAll()
                .map { it.name to formattedName(it.name, it.description) }
                .sortedWith(compareBy(comparator) { it.second })
                .associate { it.first to it.second }
    }

    override suspend fun getZones() = coroutineScope {
        val zones = zoneClient.listZonesPagedCallable()
                .futureCall(ListZonesHttpRequest.newBuilder()
                        .setProject(ProjectName.format(myProjectId))
                        .build())
                .await()

        zones.iterateAll()
                .map { zone ->
                    val region = ProjectRegionName.parse(zone.region).region
                    zone.name to listOf(formattedName(zone.name, zone.description), region)
                }
                .sortedWith(compareBy(comparator) { it.second.first() })
                .associate { it.first to it.second }
    }

    override suspend fun getMachineTypes(zone: String) = coroutineScope {
        val machineTypes = machineTypeClient.listMachineTypesPagedCallable()
                .futureCall(ListMachineTypesHttpRequest.newBuilder()
                        .setZone(ProjectZoneName.format(myProjectId, zone))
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
        getVpcHostProjects()?.let { items.addAll(block(it.name)) }

        return items
    }

    private suspend fun getVpcHostProjects(): Project? {
        return projectClient.xpnHostProjectCallable.futureCall(
            GetXpnHostProjectHttpRequest.newBuilder()
                .setProject(ProjectName.format(myProjectId))
                .build()
        ).await()
    }

    override suspend fun getNetworks() = coroutineScope {
        withVpcProjects { getNetworksForProject(it) }
            .map { it.name to formattedName(it.name, it.description) }
            .sortedWith(compareBy(comparator) { it.second })
            .associate { it.first to it.second }
    }

    private suspend fun getNetworksForProject(project: String): List<Network> {
        try {
            val networks = networkClient.listNetworksPagedCallable()
                .futureCall(
                    ListNetworksHttpRequest.newBuilder()
                        .setProject(ProjectName.format(project))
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
                val network = ProjectGlobalNetworkName.parse(subNetwork.network).network
                subNetwork.name to listOf(formattedName(subNetwork.name, subNetwork.description), network)
            }
            .sortedWith(compareBy(comparator) { it.second.first() })
            .associate { it.first to it.second }
    }

    private suspend fun getSubnetsForProject(project: String?, region: String): List<Subnetwork> {
        try {
            val subNetworks = subNetworkClient.listSubnetworksPagedCallable()
                .futureCall(
                    ListSubnetworksHttpRequest.newBuilder()
                        .setRegion(ProjectRegionName.format(project, region))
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
        val diskTypes = diskTypeClient.listDiskTypesPagedCallable()
                .futureCall(ListDiskTypesHttpRequest.newBuilder()
                        .setZone(ProjectZoneName.format(myProjectId, zone))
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
                    val zone = ProjectZoneName.parse(it.zone).zone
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
            val listed = runBlocking {
                withTimeoutOrNull(timeoutMillis) {
                    val result = mutableListOf<Instance>()
                    var page = client.aggregatedListInstancesPagedCallable()
                            .futureCall(AggregatedListInstancesHttpRequest.newBuilder()
                                    .setProject(ProjectName.format(myProjectId))
                                    .build())
                            .await()
                            .page
                    while (true) {
                        page.values.flatMapTo(result) { it.instancesList.orEmpty() }
                        if (!page.hasNextPage()) break
                        page = page.nextPageAsync.await()
                    }
                    result
                }
            }
            if (listed == null) {
                // gax can't stop the HTTP read behind the timed-out call, which keeps one of the client's
                // four threads busy until the response ends. Leave it to finish there and use a new client,
                // so that later calls don't queue behind it.
                synchronized(this) {
                    if (myInstanceClient === client) {
                        client.shutdown()
                        myClients.remove(client)
                        myInstanceClient = null
                    }
                }
            }
            listed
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

    private fun getOperation(operationId: String, projectId: String, zone: String): Operation? {
        return operationsClient.getZoneOperation(ProjectZoneOperationName.of(operationId, projectId, zone))
    }

    fun setServerId(serverId: String?) {
        myServerId = serverId
    }

    fun setProfileId(profileId: String) {
        myProfileId = profileId
    }

    private fun <T : AutoCloseable> createClient(factory: () -> T): T = synchronized(this) {
        check(!myClosed) { "Google API connector is closed" }
        factory().also { myClients.add(it) }
    }

    private fun <T : AutoCloseable> lazyClient(factory: () -> T): Lazy<T> = lazy { createClient(factory) }

    private val operationsClient: ZoneOperationClient by lazyClient {
        ZoneOperationClient.create(ZoneOperationSettings.newBuilder()
            .setCredentialsProvider(getCredentialsProvider { ZoneSettings.getDefaultServiceScopes() })
            .build())
    }

    private val projectClient: ProjectClient by lazyClient {
        ProjectClient.create(ProjectSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { ProjectSettings.getDefaultServiceScopes() })
                .apply { myEndpoint?.let { endpoint = it } }
                .build())
    }

    // Replaced after a listing timeout, see listInstances.
    private var myInstanceClient: InstanceClient? = null

    private val instanceClient: InstanceClient
        get() = synchronized(this) {
            myInstanceClient ?: createClient {
                InstanceClient.create(InstanceSettings.newBuilder()
                    .setCredentialsProvider(getCredentialsProvider { InstanceSettings.getDefaultServiceScopes() })
                    .apply { myEndpoint?.let { endpoint = it } }
                    .build())
            }.also { myInstanceClient = it }
        }

    private val imageClient: ImageClient by lazyClient {
        ImageClient.create(ImageSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { ImageSettings.getDefaultServiceScopes() })
                .build())
    }

    private val zoneClient: ZoneClient by lazyClient {
        ZoneClient.create(ZoneSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { ZoneSettings.getDefaultServiceScopes() })
                .apply { myEndpoint?.let { endpoint = it } }
                .build())
    }

    private val machineTypeClient: MachineTypeClient by lazyClient {
        MachineTypeClient.create(MachineTypeSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { MachineTypeSettings.getDefaultServiceScopes() })
                .build())
    }

    private val networkClient: NetworkClient by lazyClient {
        NetworkClient.create(NetworkSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { NetworkSettings.getDefaultServiceScopes() })
                .apply { myEndpoint?.let { endpoint = it } }
                .build())
    }

    private val subNetworkClient: SubnetworkClient by lazyClient {
        SubnetworkClient.create(SubnetworkSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { SubnetworkSettings.getDefaultServiceScopes() })
                .build())
    }

    private val diskTypeClient: DiskTypeClient by lazyClient {
        DiskTypeClient.create(DiskTypeSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { DiskTypeSettings.getDefaultServiceScopes() })
                .build())
    }

    private val instanceTemplateClient: InstanceTemplateClient by lazyClient {
        InstanceTemplateClient.create(InstanceTemplateSettings.newBuilder()
                .setCredentialsProvider(getCredentialsProvider { InstanceTemplateSettings.getDefaultServiceScopes() })
                .build())
    }

    private fun getCredentialsProvider(getScopes: () -> List<String>): CredentialsProvider {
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
