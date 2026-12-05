package gg.grounds.resourcepacks.velocity

import com.google.inject.Inject
import com.velocitypowered.api.event.EventTask
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.event.player.configuration.PlayerConfigurationEvent
import com.velocitypowered.api.event.player.configuration.PlayerFinishConfigurationEvent
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.plugin.Dependency
import com.velocitypowered.api.plugin.Plugin
import com.velocitypowered.api.plugin.annotation.DataDirectory
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ProxyServer
import com.velocitypowered.api.proxy.ServerConnection
import gg.grounds.config.ConfigStartupMode
import gg.grounds.generated.BuildInfo
import gg.grounds.i18n.Translations
import gg.grounds.proxy.api.PlayerSystemBadgeQuery
import gg.grounds.proxy.api.ProxyServiceRegistry
import gg.grounds.resourcepacks.client.PackSetClientState
import gg.grounds.resourcepacks.client.PackSetClientStatus
import gg.grounds.resourcepacks.client.PackSetSelection
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import net.kyori.adventure.text.Component
import org.slf4j.Logger

@Plugin(
    id = "plugin-resourcepacks",
    name = "Grounds ResourcePacks Plugin",
    version = BuildInfo.VERSION,
    description = "Delivers ordered resource-pack requests to players on login",
    authors = ["Grounds Development Team and contributors"],
    url = "https://github.com/groundsgg/plugin-resourcepacks",
    dependencies =
        [
            Dependency(id = "plugin-config"),
            Dependency(id = "plugin-proxy"),
            Dependency(id = "floodgate", optional = true),
        ],
)
class GroundsResourcePacksPlugin
internal constructor(
    private val dataDirectory: Path,
    private val environment: () -> Map<String, String>,
    private val configGateway: ResourcePackConfigGateway,
    private val clientFactory: ResourcePackClientFactory,
    sender: PackSender,
    private val eventRegistry: ResourcePackEventRegistry,
    private val log: ResourcePackLog,
    private val snapshotDeadline: ResourcePackSnapshotDeadline =
        ScheduledResourcePackSnapshotDeadline(),
    private val appearanceProtocol:
        (java.util.UUID) -> com.velocitypowered.api.network.ProtocolVersion? =
        {
            null
        },
    private val platformLookup: ChatPlatformLookup = ChatPlatformLookup { null },
    private val appearanceRegistry: PlayerChatAppearanceRegistry = NoopPlayerChatAppearanceRegistry,
    private val chatStyleBridge: PlayerChatStyleBridge = NoopPlayerChatStyleBridge,
    private val sidebarStyleBridge: PlayerChatStyleBridge = NoopPlayerChatStyleBridge,
    private val dialogueStyleBridge: PlayerChatStyleBridge = NoopPlayerChatStyleBridge,
    private val systemBadgeStyleBridge: PlayerChatStyleBridge = NoopPlayerChatStyleBridge,
    private val registerSystemBadges: (PlayerSystemBadgeQuery) -> Unit = {},
    private val unregisterSystemBadges: () -> Unit = {},
    private val sidebarProtocol: (java.util.UUID) -> Int? = { appearanceProtocol(it)?.protocol },
    private val hudRegistry: PlayerHudAppearanceRegistry = NoopPlayerHudAppearanceRegistry,
    private val appliedHashes: (java.util.UUID) -> Set<String> = { emptySet() },
    downloadDeadline: ResourcePackAdmissionDeadline = ScheduledResourcePackAdmissionDeadline(),
    maxActivePacks: Int = 4096,
    maxWaitingForSnapshot: Int = 4096,
) {
    @Inject
    constructor(
        proxy: ProxyServer,
        @DataDirectory dataDirectory: Path,
        logger: Logger,
    ) : this(
        dataDirectory,
        { System.getenv() },
        VelocityResourcePackConfigGateway(proxy),
        DefaultResourcePackClientFactory,
        VelocityPlayerPackSender,
        VelocityResourcePackEventRegistry(proxy),
        Slf4jResourcePackLog(logger),
        appearanceProtocol = { playerId ->
            proxy.getPlayer(playerId).orElse(null)?.protocolVersion
        },
        platformLookup = FloodgateChatPlatformLookup.create(logger),
        appearanceRegistry = ProxyPlayerChatAppearanceRegistry,
        hudRegistry = ProxyPlayerHudAppearanceRegistry,
        appliedHashes = { id ->
            proxy
                .getPlayer(id)
                .orElse(null)
                ?.appliedResourcePacks
                ?.mapNotNull { pack ->
                    pack.hash?.joinToString("") { "%02x".format(it.toInt() and 255) }
                }
                ?.toSet() ?: emptySet()
        },
        chatStyleBridge =
            VelocityPlayerChatStyleBridge(
                registerChannel = { proxy.channelRegistrar.register(it) },
                unregisterChannel = { proxy.channelRegistrar.unregister(it) },
            ),
        dialogueStyleBridge =
            VelocityPlayerChatStyleBridge(
                registerChannel = { proxy.channelRegistrar.register(it) },
                unregisterChannel = { proxy.channelRegistrar.unregister(it) },
                channelId = DialogueAppearanceEnvironment.CHANNEL,
                encode = { id, snapshot ->
                    DialoguePackPayload.encode(
                        id,
                        snapshot,
                        DialogueAppearanceEnvironment.from(System.getenv()).assetPin,
                    )
                },
            ),
        systemBadgeStyleBridge =
            VelocityPlayerChatStyleBridge(
                registerChannel = { proxy.channelRegistrar.register(it) },
                unregisterChannel = { proxy.channelRegistrar.unregister(it) },
                channelId = "grounds:system_badges",
            ),
        registerSystemBadges = {
            ProxyServiceRegistry.register(PlayerSystemBadgeQuery::class.java, it)
        },
        unregisterSystemBadges = {
            ProxyServiceRegistry.unregister(PlayerSystemBadgeQuery::class.java)
        },
        sidebarStyleBridge =
            VelocityPlayerChatStyleBridge(
                registerChannel = { proxy.channelRegistrar.register(it) },
                unregisterChannel = { proxy.channelRegistrar.unregister(it) },
                channelId = SidebarAppearanceEnvironment.CHANNEL,
            ),
    )

    private val lifecycle = Any()
    private val initialized = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val metrics = ResourcePackMetrics()
    private val configured = AtomicReference<ResourcePackSettings?>(null)
    private val state = AtomicReference(closedState())
    private val lastLoggedStatus = AtomicReference<PackSetClientStatus?>(null)
    private val configurationWaiter = ResourcePackConfigurationWaiter()
    private val appearanceTracker = AtomicReference<PlayerChatAppearanceTracker?>(null)
    private val dialogueTracker = AtomicReference<PlayerChatAppearanceTracker?>(null)
    private val systemBadgeTracker = AtomicReference<PlayerChatAppearanceTracker?>(null)
    private val sidebarTracker = AtomicReference<PlayerChatAppearanceTracker?>(null)
    private val hudTracker = AtomicReference<PlayerChatAppearanceTracker?>(null)
    private val messages =
        Translations.forBundle("gg.grounds.resourcepacks.messages", javaClass.classLoader)
    private val deadlines = Any()
    private val initialDeadlines = HashMap<java.util.UUID, InitialDeadline>()
    private val coordinator =
        ResourcePackCoordinator(
            settings = configured::get,
            clientState = state::get,
            sender =
                PackSender { player, request ->
                    sender.send(player, request)
                    metrics.requested()
                },
            requestFactory = VelocityPackRequestFactory(),
            deliveryObserver =
                ResourcePackDeliveryObserver { player, prepared ->
                    publishChatStyle(player)
                    log.info(
                        "Resource-pack request sent (playerId=${player.uniqueId}, " +
                            "targetId=${prepared.targetId}, fingerprint=${prepared.fingerprint}, " +
                            "packCount=${prepared.packIds.size})"
                    )
                },
            deliveryExpectation =
                ResourcePackDeliveryExpectation { player, prepared ->
                    synchronized(deadlines) {
                        if (initialDeadlines[player.uniqueId]?.player === player) {
                            appearanceTracker.get()?.offered(player.uniqueId, prepared.packHashes)
                            sidebarTracker.get()?.offered(player.uniqueId, prepared.packHashes)
                            dialogueTracker.get()?.offered(player.uniqueId, prepared.packHashes)
                            systemBadgeTracker.get()?.offered(player.uniqueId, prepared.packHashes)
                            hudTracker.get()?.offered(player.uniqueId, prepared.packHashes)
                        }
                    }
                    configurationWaiter.expect(player.uniqueId, prepared.packIds)
                },
            initialDeliveryCompleted =
                InitialPackDeliveryCompletion(::completeInitialConfiguration),
            deadline = downloadDeadline,
            deliveryFailed = ::packDeliveryFailed,
            maxActivePacks = maxActivePacks,
            maxWaitingForSnapshot = maxWaitingForSnapshot,
        )

    private var client: ResourcePackClient? = null
    private var clientListener: AutoCloseable? = null
    private var configListener: AutoCloseable? = null
    private var statusListener: ResourcePackStatusListener? = null

    @Subscribe
    fun onInitialize(@Suppress("UNUSED_PARAMETER") event: ProxyInitializeEvent) {
        if (!initialized.compareAndSet(false, true)) return
        val deployment = environment()
        val tracker =
            PlayerChatAppearanceTracker(ChatAppearanceEnvironment.from(deployment).fontPackSha1s)
        appearanceTracker.set(tracker)
        dialogueTracker.set(
            PlayerChatAppearanceTracker(DialogueAppearanceEnvironment.from(deployment).hashes)
        )
        val badgeTracker =
            PlayerChatAppearanceTracker(
                ChatAppearanceEnvironment.from(deployment, "SYSTEM_BADGE_PACK_SHA1S").fontPackSha1s
            )
        systemBadgeTracker.set(badgeTracker)
        registerSystemBadges(
            PlayerSystemBadgeQuery { playerId ->
                isBadgeClient(playerId) && badgeTracker.chatFontReady(playerId)
            }
        )
        sidebarTracker.set(
            PlayerChatAppearanceTracker(SidebarAppearanceEnvironment.from(deployment))
        )
        appearanceRegistry.register(
            ResourcePackPlayerChatAppearanceQuery(appearanceProtocol, platformLookup, tracker)
        )
        val hudHashes = HudAppearanceEnvironment.from(deployment)
        val hud = PlayerChatAppearanceTracker(hudHashes)
        hudTracker.set(hud)
        hudRegistry.register(
            ResourcePackPlayerHudAppearanceQuery(
                hud,
                hudHashes,
                sidebarProtocol,
                platformLookup,
                appliedHashes,
            )
        )
        chatStyleBridge.register()
        sidebarStyleBridge.register()
        dialogueStyleBridge.register()
        systemBadgeStyleBridge.register()
        val definition = resourcePackSettingsDefinition(bootstrapPackSetChannel(deployment))
        val deploymentEnvironment = ResourcePackEnvironment.from(deployment).deploymentEnvironment
        val listener =
            ResourcePackStatusListener(
                metrics,
                coordinator::observeStatus,
                log,
                statusObserver@{ ownership, packId, status ->
                    val player = ownership.session.player
                    val playerId = player.uniqueId
                    if (
                        ownership.initial &&
                            ownership.required &&
                            !status.isIntermediate &&
                            status != PlayerResourcePackStatusEvent.Status.SUCCESSFUL
                    ) {
                        abortInitial(playerId, ownership.session, ResourcePacksMessage.PACKS_FAILED)
                        return@statusObserver
                    }
                    val observed =
                        synchronized(deadlines) {
                            if (stopped.get()) return@synchronized null
                            val initial =
                                initialDeadlines[playerId]?.takeIf {
                                    it.session === ownership.session
                                } ?: return@synchronized null
                            val publishAppearance =
                                when (status) {
                                    PlayerResourcePackStatusEvent.Status.SUCCESSFUL -> {
                                        tracker.loaded(playerId, packId)
                                        sidebarTracker.get()?.loaded(playerId, packId)
                                        dialogueTracker.get()?.loaded(playerId, packId)
                                        systemBadgeTracker.get()?.loaded(playerId, packId)
                                        hudTracker.get()?.loaded(playerId, packId)
                                        true
                                    }
                                    PlayerResourcePackStatusEvent.Status.ACCEPTED,
                                    PlayerResourcePackStatusEvent.Status.DOWNLOADED -> false
                                    else -> {
                                        tracker.failed(playerId, packId)
                                        sidebarTracker.get()?.failed(playerId, packId)
                                        dialogueTracker.get()?.failed(playerId, packId)
                                        systemBadgeTracker.get()?.failed(playerId, packId)
                                        hudTracker.get()?.failed(playerId, packId)
                                        true
                                    }
                                }
                            ObservedPackStatus(initial, publishAppearance)
                        } ?: return@statusObserver
                    try {
                        publishDialogueStyle(player)
                        if (observed.publishAppearance)
                            captureChatStyle(player)?.let { chatStyleBridge.send(player, it) }
                        if (observed.publishAppearance) publishSystemBadgeStyle(player)
                        publishSidebarStyle(player)
                    } finally {
                        if (ownership.initial)
                            configurationWaiter.onStatus(
                                playerId,
                                packId,
                                status,
                                observed.initial.completion,
                            )
                    }
                },
            )
        statusListener = listener
        eventRegistry.register(this, listener)

        val result =
            configGateway.register(
                definition = definition,
                app = "network",
                environment = deploymentEnvironment,
                mode = ConfigStartupMode.DEGRADED,
            )
        val subscription = configGateway.onChange(definition, ::applySettings)
        configListener = subscription
        if (!result.isUsable()) {
            log.warn(
                "Resource-pack configuration not ready (status=${result.status}, " +
                    "reason=${normalizeDiagnosticReason(result.reason)})"
            )
        }
        subscription.deliverLatestIfAvailable()
    }

    @Subscribe
    fun onPlayerConfiguration(event: PlayerConfigurationEvent): EventTask? {
        if (stopped.get()) return null
        val playerId = event.player().uniqueId
        val completion = CompletableFuture<Void>()
        val session = coordinator.newInitialSession(event.player(), completion)
        val initial = InitialDeadline(event.player(), completion, session)
        var previous: CompletableFuture<Void>? = null
        var previousDisconnect: CompletableFuture<Void>? = null
        var replacedHandle: AutoCloseable? = null
        var registered = false
        try {
            val delivery =
                coordinator.onLogin(event.player(), session) {
                    synchronized(deadlines) {
                        if (stopped.get()) return@synchronized false
                        val current = initialDeadlines[playerId]
                        previous = configurationWaiter.begin(playerId, completion)
                        previousDisconnect = current?.session?.disconnectQueued
                        if (current?.player !== event.player()) {
                            appearanceTracker.get()?.reset(playerId)
                            sidebarTracker.get()?.reset(playerId)
                            dialogueTracker.get()?.reset(playerId)
                            systemBadgeTracker.get()?.reset(playerId)
                            hudTracker.get()?.reset(playerId)
                        }
                        replacedHandle = initialDeadlines.put(playerId, initial)?.handle
                        registered = true
                        true
                    }
                }
            when (delivery) {
                InitialPackDelivery.SENT,
                InitialPackDelivery.NO_REQUEST ->
                    if (registered) configurationWaiter.seal(playerId, completion)
                    else completion.complete(null)
                InitialPackDelivery.WAITING_FOR_SNAPSHOT -> scheduleSnapshotDeadline(initial)
                InitialPackDelivery.REJECTED -> rejectInitialAdmission(playerId, session)
                InitialPackDelivery.SEND_FAILED ->
                    abortInitial(playerId, session, ResourcePacksMessage.PACKS_UNAVAILABLE)
                InitialPackDelivery.EXISTING_SESSION ->
                    return existingConfigurationTask(playerId, event.player())
            }
        } catch (failure: Throwable) {
            if (registered) abortInitial(playerId, session, ResourcePacksMessage.PACKS_UNAVAILABLE)
            throw failure
        } finally {
            try {
                replacedHandle?.close()
            } finally {
                previous?.let { wait ->
                    val closing = previousDisconnect
                    if (closing == null) wait.complete(null)
                    else closing.thenRun { wait.complete(null) }
                }
            }
        }
        return if (completion.isDone) null else EventTask.resumeWhenComplete(completion)
    }

    private fun existingConfigurationTask(playerId: java.util.UUID, player: Player): EventTask? {
        val existing =
            synchronized(deadlines) { initialDeadlines[playerId]?.takeIf { it.player === player } }
                ?: return null
        val session = existing.session
        val closing =
            session.disconnectQueued
                ?: return existing.completion
                    .takeUnless { it.isDone }
                    ?.let(EventTask::resumeWhenComplete)
        if (closing.isDone) return null
        retryDisconnect(playerId, session)
        // A closing connection needs at most one continuation in addition to the original wait.
        return EventTask.withContinuation { continuation ->
            if (closing.isDone) continuation.resume()
            else if (session.disconnectWaiterAttached.compareAndSet(false, true))
                closing.thenRun(continuation::resume)
        }
    }

    private fun retryDisconnect(playerId: java.util.UUID, session: InitialDeliverySession) {
        if (
            !session.disconnectRetryAvailable.get() ||
                !coordinator.ownsSession(playerId, session) ||
                !session.disconnectRetryAvailable.compareAndSet(true, false)
        )
            return
        try {
            if (session.player.isActive) {
                // After a failed enqueue, release the configuration only on DisconnectEvent.
                session.player.disconnect(
                    session.disconnectReason ?: Component.translatable("disconnect.disconnected")
                )
            }
        } catch (failure: Exception) {
            log.warn(
                "Resource-pack disconnect failed (attempt=retry, errorType=${failure.javaClass.simpleName})"
            )
        }
    }

    @Subscribe
    fun onDisconnect(event: DisconnectEvent) {
        val disconnected =
            synchronized(deadlines) {
                val initial =
                    initialDeadlines[event.player.uniqueId]?.takeIf { it.player === event.player }
                        ?: return@synchronized null
                initialDeadlines.remove(event.player.uniqueId)
                hudTracker.get()?.forget(event.player.uniqueId)
                DisconnectedPlayer(
                    initial,
                    appearanceTracker.get()?.disconnectSnapshot(event.player.uniqueId),
                    sidebarTracker.get()?.disconnectSnapshot(event.player.uniqueId),
                    dialogueTracker.get()?.disconnectSnapshot(event.player.uniqueId),
                    systemBadgeTracker.get()?.disconnectSnapshot(event.player.uniqueId),
                )
            } ?: return
        coordinator.forget(event.player.uniqueId, disconnected.initial.session)
        try {
            disconnected.initial.handle?.close()
        } finally {
            configurationWaiter.forget(event.player.uniqueId, disconnected.initial.completion)
            disconnected.initial.session.completeDisconnect()
        }
        disconnected.dialogueAppearance?.let { dialogueStyleBridge.send(event.player, it) }
        disconnected.appearance?.let { chatStyleBridge.send(event.player, it) }
        disconnected.systemBadgeAppearance?.let { systemBadgeStyleBridge.send(event.player, it) }
        disconnected.sidebarAppearance?.let { sidebarStyleBridge.send(event.player, it) }
    }

    @Subscribe
    fun onPlayerFinishConfiguration(event: PlayerFinishConfigurationEvent) {
        if (stopped.get()) return
        val target = event.server()
        // This event is awaited before the client acknowledges configuration. Send directly to
        // the pending backend: player.currentServer may still identify the previous game.
        publishChatStyle(event.player(), target)
    }

    @Subscribe
    fun onServerPostConnect(event: ServerPostConnectEvent) {
        val initial = synchronized(deadlines) { initialDeadlines[event.player.uniqueId] }
        if (
            !stopped.get() &&
                event.previousServer != null &&
                initial != null &&
                initial.player === event.player &&
                initial.completion.isDone
        )
            coordinator.onServerSwitch(event.player, initial.session)
        if (!stopped.get()) publishChatStyle(event.player)
    }

    @Subscribe
    fun onPluginMessage(event: PluginMessageEvent) {
        if (
            event.identifier == chatStyleBridge.identifier ||
                event.identifier == sidebarStyleBridge.identifier ||
                event.identifier == dialogueStyleBridge.identifier ||
                event.identifier == systemBadgeStyleBridge.identifier
        ) {
            event.result = PluginMessageEvent.ForwardResult.handled()
        }
    }

    @Subscribe
    fun onShutdown(@Suppress("UNUSED_PARAMETER") event: ProxyShutdownEvent) {
        if (!stopped.compareAndSet(false, true)) return
        var configToClose: AutoCloseable? = null
        var clientListenerToClose: AutoCloseable? = null
        var statusToUnregister: ResourcePackStatusListener? = null
        var clientToClose: ResourcePackClient? = null
        coordinator.clear()
        appearanceTracker.getAndSet(null)?.clear()
        sidebarTracker.getAndSet(null)?.clear()
        dialogueTracker.getAndSet(null)?.clear()
        systemBadgeTracker.getAndSet(null)?.clear()
        unregisterSystemBadges()
        hudTracker.getAndSet(null)?.clear()
        hudRegistry.unregister()
        appearanceRegistry.unregister()
        chatStyleBridge.unregister()
        sidebarStyleBridge.unregister()
        dialogueStyleBridge.unregister()
        systemBadgeStyleBridge.unregister()
        snapshotDeadline.close()
        val abandoned =
            synchronized(deadlines) {
                initialDeadlines.values.toList().also { initialDeadlines.clear() }
            }
        abandoned.forEach {
            it.handle?.close()
            it.session.completeDisconnect()
        }
        configurationWaiter.clear()
        synchronized(lifecycle) {
            configToClose = configListener
            configListener = null
            clientListenerToClose = clientListener
            clientListener = null
            statusToUnregister = statusListener
            statusListener = null
            clientToClose = client
            client = null
            configured.set(null)
        }
        configToClose?.close()
        clientListenerToClose?.close()
        statusToUnregister?.let { eventRegistry.unregister(this, it) }
        clientToClose?.close()
        state.set(closedState())
    }

    private fun publishChatStyle(
        player: com.velocitypowered.api.proxy.Player,
        target: ServerConnection? = null,
    ) {
        publishDialogueStyle(player, target)
        val snapshot = captureChatStyle(player) ?: return
        sendStyle(chatStyleBridge, player, snapshot, target)
        publishSidebarStyle(player, target)
        publishSystemBadgeStyle(player, target)
    }

    private fun isBadgeClient(playerId: java.util.UUID): Boolean =
        appearanceProtocol(playerId) != null && platformLookup.isBedrock(playerId) == false

    private fun publishSystemBadgeStyle(
        player: com.velocitypowered.api.proxy.Player,
        target: ServerConnection? = null,
    ) {
        val snapshot =
            synchronized(deadlines) {
                if (stopped.get() || initialDeadlines[player.uniqueId]?.player !== player)
                    return@synchronized null
                systemBadgeTracker.get()?.snapshot(player.uniqueId) {
                    isBadgeClient(player.uniqueId)
                }
            } ?: return
        sendStyle(systemBadgeStyleBridge, player, snapshot, target)
    }

    private fun publishSidebarStyle(
        player: com.velocitypowered.api.proxy.Player,
        target: ServerConnection? = null,
    ) {
        val snapshot =
            synchronized(deadlines) {
                if (stopped.get() || initialDeadlines[player.uniqueId]?.player !== player)
                    return@synchronized null
                sidebarTracker.get()?.snapshot(player.uniqueId) {
                    SidebarAppearanceEnvironment.eligible(
                        sidebarProtocol(player.uniqueId),
                        platformLookup.isBedrock(player.uniqueId),
                    )
                }
            } ?: return
        sendStyle(sidebarStyleBridge, player, snapshot, target)
    }

    private fun publishDialogueStyle(
        player: com.velocitypowered.api.proxy.Player,
        target: ServerConnection? = null,
    ) {
        val snapshot =
            synchronized(deadlines) {
                if (stopped.get() || initialDeadlines[player.uniqueId]?.player !== player)
                    return@synchronized null
                dialogueTracker.get()?.snapshot(player.uniqueId) {
                    DialogueAppearanceEnvironment.eligible(
                        sidebarProtocol(player.uniqueId),
                        platformLookup.isBedrock(player.uniqueId),
                    )
                }
            } ?: return
        sendStyle(dialogueStyleBridge, player, snapshot, target)
    }

    private fun sendStyle(
        bridge: PlayerChatStyleBridge,
        player: com.velocitypowered.api.proxy.Player,
        snapshot: PlayerChatStyleSnapshot,
        target: ServerConnection?,
    ) {
        if (target == null) bridge.send(player, snapshot)
        else bridge.sendTo(target, player, snapshot)
    }

    private fun captureChatStyle(
        player: com.velocitypowered.api.proxy.Player
    ): PlayerChatStyleSnapshot? =
        synchronized(deadlines) {
            if (stopped.get()) return@synchronized null
            if (initialDeadlines[player.uniqueId]?.player !== player) return@synchronized null
            appearanceTracker.get()?.snapshot(player.uniqueId) {
                appearanceProtocol(player.uniqueId) != null &&
                    platformLookup.isBedrock(player.uniqueId) == false
            }
        }

    fun runtimeStatus(): ResourcePackRuntimeStatus {
        val value = state.get()
        val counts = metrics.snapshot()
        return ResourcePackRuntimeStatus(
            value.status,
            value.current?.fingerprint,
            value.degradedFallback?.fingerprint,
            normalizeDiagnosticReason(value.lastError),
            counts.requested,
            counts.accepted,
            counts.downloaded,
            counts.failed,
            counts.declined,
        )
    }

    private fun applySettings(next: ResourcePackSettings) {
        if (stopped.get()) return
        val nextSource =
            try {
                require(next.downloadTimeoutSeconds > 0)
                next.toClientSource()
            } catch (_: IllegalArgumentException) {
                log.warn("Resource-pack settings rejected (reason=invalid_settings)")
                return
            } catch (_: URISyntaxException) {
                log.warn("Resource-pack settings rejected (reason=invalid_settings)")
                return
            }

        log.info(
            "Resource-pack settings applied (source=${sourceLogValue(nextSource)}, " +
                "enabled=${next.enabled}, required=${next.required})"
        )

        coordinator.reconcileSettings {
            synchronized(lifecycle) {
                if (stopped.get()) {
                    false
                } else {
                    val previous = configured.get()
                    val existing = client
                    if (existing == null) {
                        Files.createDirectories(dataDirectory)
                        val created =
                            clientFactory.create(nextSource, dataDirectory.resolve("packset-cache"))
                        clientListener = created.addListener(::onClientState)
                        client = created
                        configured.set(next)
                        state.set(created.state())
                        created.start()
                    } else {
                        configured.set(next)
                        if (previous?.toClientSource() != nextSource)
                            existing.reconfigure(nextSource)
                    }
                    true
                }
            }
        }
    }

    private fun onClientState(next: PackSetClientState) {
        synchronized(lifecycle) {
            if (stopped.get()) return
            state.set(next)
        }
        val previousStatus = lastLoggedStatus.getAndSet(next.status)
        if (next.status in LOGGED_STATES && previousStatus != next.status) {
            log.info(
                "Resource-pack client transition (status=${next.status}, " +
                    "source=${sourceLogValue(next.source)}, " +
                    "currentFingerprint=${next.current?.fingerprint}, " +
                    "fallbackFingerprint=${next.degradedFallback?.fingerprint}, " +
                    "reason=${normalizeDiagnosticReason(next.lastError)})"
            )
        }
        if (!stopped.get()) coordinator.onSnapshot(next)
    }

    private fun completeInitialConfiguration(
        playerId: java.util.UUID,
        session: InitialDeliverySession,
        delivery: InitialPackDelivery,
    ) {
        when (delivery) {
            InitialPackDelivery.REJECTED -> return rejectInitialAdmission(playerId, session)
            InitialPackDelivery.SEND_FAILED ->
                return abortInitial(playerId, session, ResourcePacksMessage.PACKS_UNAVAILABLE)
            else -> Unit
        }
        val initial =
            synchronized(deadlines) {
                initialDeadlines[playerId]
                    ?.takeIf { it.session === session }
                    ?.also { it.ready = true }
            } ?: return
        val handle = synchronized(deadlines) { initial.handle.also { initial.handle = null } }
        handle?.close()
        configurationWaiter.seal(playerId, initial.completion)
    }

    private fun scheduleSnapshotDeadline(session: InitialDeadline) {
        val handle =
            snapshotDeadline.schedule { expireInitialDelivery(session.player.uniqueId, session) }
        synchronized(deadlines) {
            if (
                initialDeadlines[session.player.uniqueId] === session &&
                    !session.ready &&
                    !stopped.get() &&
                    configurationWaiter.isPending(session.player.uniqueId, session.completion)
            )
                session.handle = handle
            else handle.close()
        }
    }

    private fun sourceLogValue(source: gg.grounds.resourcepacks.client.PackSetSource): String =
        when (val selection = source.selection) {
            is PackSetSelection.Channel -> "channel:${selection.channel.name.lowercase()}"
            is PackSetSelection.Release -> "release:${displayReleaseId(selection.id)}"
        }

    private fun displayReleaseId(id: String): String =
        if (id.length <= 123) id else "${id.take(120)}..."

    private fun expireInitialDelivery(playerId: java.util.UUID, session: InitialDeadline) {
        if (coordinator.cancelInitial(playerId, session.session))
            abortInitial(playerId, session.session, ResourcePacksMessage.PACKS_UNAVAILABLE)
    }

    private fun rejectInitialAdmission(playerId: java.util.UUID, session: InitialDeliverySession) {
        log.warn("Resource-pack offer rejected (phase=configuration, reason=admission_limit)")
        abortInitial(playerId, session, ResourcePacksMessage.PACKS_BUSY)
    }

    private fun packDeliveryFailed(
        session: InitialDeliverySession,
        initial: Boolean,
        required: Boolean,
        failure: PackDeliveryFailure,
    ) {
        val playerId = session.player.uniqueId
        log.warn(
            "Resource-pack offer ended (phase=${if (initial) "configuration" else "switch"}, reason=${failure.name.lowercase()})"
        )
        if (required) {
            val message =
                if (failure == PackDeliveryFailure.TIMEOUT) ResourcePacksMessage.PACKS_TIMED_OUT
                else ResourcePacksMessage.PACKS_UNAVAILABLE
            abortInitial(playerId, session, message)
        } else if (initial) {
            val completion =
                synchronized(deadlines) {
                    initialDeadlines[playerId]?.takeIf { it.session === session }?.completion
                } ?: return
            configurationWaiter.forget(playerId, completion)
        }
    }

    private fun abortInitial(
        playerId: java.util.UUID,
        session: InitialDeliverySession,
        message: ResourcePacksMessage,
    ) {
        coordinator.closeSession(playerId, session) ?: session.disconnectQueued ?: return
        if (stopped.get() || !session.disconnectStarted.compareAndSet(false, true)) return
        val initial =
            synchronized(deadlines) {
                initialDeadlines[playerId]
                    ?.takeIf { it.session === session }
                    ?.also { current ->
                        configurationWaiter.detach(playerId, current.completion)
                        appearanceTracker.get()?.forget(playerId)
                        sidebarTracker.get()?.forget(playerId)
                        dialogueTracker.get()?.forget(playerId)
                        systemBadgeTracker.get()?.forget(playerId)
                        hudTracker.get()?.forget(playerId)
                    }
            }
        initial?.handle?.close()
        val reason =
            try {
                messages.render(message, session.player)
            } catch (_: Exception) {
                log.warn(
                    "Resource-pack disconnect message could not be rendered (messageKey=${message.id})"
                )
                Component.translatable("disconnect.disconnected")
            }
        session.disconnectReason = reason
        try {
            session.player.disconnect(reason)
            session.completeDisconnect()
        } catch (failure: Exception) {
            session.disconnectRetryAvailable.set(true)
            log.warn(
                "Resource-pack disconnect failed (attempt=initial, errorType=${failure.javaClass.simpleName})"
            )
            retryDisconnect(playerId, session)
        }
    }

    private class InitialDeadline(
        val player: com.velocitypowered.api.proxy.Player,
        val completion: CompletableFuture<Void>,
        val session: InitialDeliverySession,
    ) {
        var handle: AutoCloseable? = null
        var ready = false
    }

    private data class ObservedPackStatus(
        val initial: InitialDeadline,
        val publishAppearance: Boolean,
    )

    private data class DisconnectedPlayer(
        val initial: InitialDeadline,
        val appearance: PlayerChatStyleSnapshot?,
        val sidebarAppearance: PlayerChatStyleSnapshot?,
        val dialogueAppearance: PlayerChatStyleSnapshot?,
        val systemBadgeAppearance: PlayerChatStyleSnapshot?,
    )

    private companion object {
        val LOGGED_STATES =
            setOf(
                PackSetClientStatus.READY,
                PackSetClientStatus.DEGRADED,
                PackSetClientStatus.UNAVAILABLE,
            )

        fun closedState(): PackSetClientState =
            PackSetClientState(
                ResourcePackSettings().toClientSource(),
                null,
                null,
                PackSetClientStatus.CLOSED,
                null,
            )
    }
}
