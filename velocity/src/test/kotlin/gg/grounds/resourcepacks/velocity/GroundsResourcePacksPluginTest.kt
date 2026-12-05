package gg.grounds.resourcepacks.velocity

import com.velocitypowered.api.event.Continuation
import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.connection.DisconnectEvent
import com.velocitypowered.api.event.connection.PluginMessageEvent
import com.velocitypowered.api.event.connection.PostLoginEvent
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent
import com.velocitypowered.api.event.player.ServerPostConnectEvent
import com.velocitypowered.api.event.player.configuration.PlayerConfigurationEvent
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent
import com.velocitypowered.api.network.ProtocolVersion
import com.velocitypowered.api.plugin.Plugin
import com.velocitypowered.api.proxy.Player
import com.velocitypowered.api.proxy.ServerConnection
import gg.grounds.config.ConfigDefinition
import gg.grounds.config.ConfigDefinitionNotReadyException
import gg.grounds.config.ConfigRegistrationResult
import gg.grounds.config.ConfigStartupMode
import gg.grounds.generated.BuildInfo
import gg.grounds.proxy.api.PlayerChatAppearanceQuery
import gg.grounds.proxy.api.PlayerSystemBadgeQuery
import gg.grounds.resourcepacks.client.PackSetClientState
import gg.grounds.resourcepacks.client.PackSetClientStatus
import gg.grounds.resourcepacks.client.PackSetSelection
import gg.grounds.resourcepacks.client.PackSetSource
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import net.kyori.adventure.resource.ResourcePackRequest

class GroundsResourcePacksPluginTest {
    // Break caught: Velocity cannot load the plugin or order plugin-config before it with bad
    // metadata.
    @Test
    fun `annotation uses canonical id generated version and required config dependency`() {
        val annotation = GroundsResourcePacksPlugin::class.java.getAnnotation(Plugin::class.java)

        assertEquals("plugin-resourcepacks", annotation.id)
        assertEquals(BuildInfo.VERSION, annotation.version)
        assertEquals(
            listOf("plugin-config" to false, "plugin-proxy" to false, "floodgate" to true),
            annotation.dependencies.map { it.id to it.optional },
        )
    }

    // Break caught: using Velocity's legacy single-pack API drops order, prompt, and required
    // flags.
    @Test
    fun `velocity sender forwards the complete Adventure request`() {
        val settings = settings()
        val request =
            VelocityPackRequestFactory()
                .request(settings, readyState(settings, snapshot(settings)))!!
        var received: ResourcePackRequest? = null
        val player =
            Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) {
                proxy,
                method,
                args ->
                when (method.name) {
                    "sendResourcePacks" -> {
                        received = args!!.single() as ResourcePackRequest
                        null
                    }
                    "equals" -> proxy === args?.singleOrNull()
                    "hashCode" -> 1
                    else -> defaultValue(method.returnType)
                }
            } as Player

        VelocityPlayerPackSender.send(player, request)

        assertSame(request, received)
    }

    @Test
    fun `appearance query is registered loaded and withdrawn with plugin lifecycle`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val registry = RecordingPlayerChatAppearanceRegistry()
        val bridge = RecordingPlayerChatStyleBridge(connected = false)
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        var sends = 0
        val plugin =
            plugin(
                gateway,
                clients,
                sender = PackSender { _, _ -> sends++ },
                events = events,
                environment =
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "CHAT_FONT_PACK_SHA1S" to "1".repeat(40),
                    ),
                appearanceProtocol = { ProtocolVersion.MINECRAFT_1_21_9 },
                platformLookup = ChatPlatformLookup { false },
                appearanceRegistry = registry,
                chatStyleBridge = bridge,
            )

        plugin.onInitialize(ProxyInitializeEvent())
        assertEquals(1, bridge.registrations)
        val query = requireNotNull(registry.query)
        val initialSnapshot = snapshot(initial, packs = listOf(resolvedPack(role = "platform")))
        val client = clients.created.single()
        client.emit(readyState(initial, initialSnapshot))
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        assertFalse(query.appearanceOf(online.uniqueId).chatFontReady)

        terminalStatus(events, online)
        assertTrue(query.appearanceOf(online.uniqueId).chatFontReady)
        assertEquals(emptyList(), bridge.snapshots)

        val sendsBeforeRepeatedConfiguration = sends
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        assertEquals(sendsBeforeRepeatedConfiguration, sends)
        assertTrue(query.appearanceOf(online.uniqueId).chatFontReady)

        bridge.connected = true
        plugin.onServerPostConnect(ServerPostConnectEvent(online, null))
        assertEquals(listOf(true), bridge.snapshots.map { it.second.ready })

        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        assertEquals(1, sends)
        assertTrue(query.appearanceOf(online.uniqueId).chatFontReady)
        assertEquals(listOf(true, true), bridge.snapshots.map { it.second.ready })

        client.emit(
            readyState(
                initial,
                snapshot(initial, sequence = 2, packs = listOf(resolvedPack(role = "platform"))),
            )
        )
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        assertEquals(2, sends)
        assertFalse(query.appearanceOf(online.uniqueId).chatFontReady)
        assertEquals(listOf(true, true, false, false), bridge.snapshots.map { it.second.ready })
        terminalStatus(events, online)
        assertTrue(query.appearanceOf(online.uniqueId).chatFontReady)
        assertEquals(
            listOf(true, true, false, false, true),
            bridge.snapshots.map { it.second.ready },
        )

        packStatus(events, online, PlayerResourcePackStatusEvent.Status.FAILED_DOWNLOAD)
        assertFalse(bridge.snapshots.last().second.ready)
        terminalStatus(events, online)
        plugin.onDisconnect(DisconnectEvent(online, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        assertEquals(
            listOf(false, true, false),
            bridge.snapshots.takeLast(3).map { it.second.ready },
        )
        assertTrue(
            bridge.snapshots.zipWithNext().all { (first, second) ->
                second.second.revision > first.second.revision
            }
        )

        plugin.onShutdown(ProxyShutdownEvent())
        assertEquals(1, registry.unregisters)
        assertEquals(1, bridge.unregistrations)
        assertFalse(query.appearanceOf(online.uniqueId).chatFontReady)
    }

    @Test
    fun `loaded pack stays false for linked Bedrock and unknown platform`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val bridge = RecordingPlayerChatStyleBridge()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        var bedrock: Boolean? = true
        val plugin =
            plugin(
                gateway,
                clients,
                events = events,
                environment =
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "CHAT_FONT_PACK_SHA1S" to "1".repeat(40),
                    ),
                appearanceProtocol = { ProtocolVersion.MINECRAFT_1_21_9 },
                platformLookup = ChatPlatformLookup { bedrock },
                chatStyleBridge = bridge,
            )

        plugin.onInitialize(ProxyInitializeEvent())
        clients.created
            .single()
            .emit(
                readyState(
                    initial,
                    snapshot(initial, packs = listOf(resolvedPack(role = "platform"))),
                )
            )
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        terminalStatus(events, online)
        assertFalse(bridge.snapshots.last().second.ready)

        bedrock = null
        plugin.onServerPostConnect(ServerPostConnectEvent(online, null))
        assertFalse(bridge.snapshots.last().second.ready)

        bedrock = false
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        assertTrue(bridge.snapshots.last().second.ready)
    }

    @Test
    fun `chat style channel blocks client and server supplied packets`() {
        val bridge = RecordingPlayerChatStyleBridge()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready()),
                FakeClientFactory(),
                chatStyleBridge = bridge,
            )
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val server =
            Proxy.newProxyInstance(
                ServerConnection::class.java.classLoader,
                arrayOf(ServerConnection::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args?.singleOrNull()
                    "hashCode" -> 1
                    else -> defaultValue(method.returnType)
                }
            } as ServerConnection

        val clientPacket = PluginMessageEvent(online, server, bridge.identifier, byteArrayOf(1))
        val serverPacket = PluginMessageEvent(server, online, bridge.identifier, byteArrayOf(1))
        plugin.onPluginMessage(clientPacket)
        plugin.onPluginMessage(serverPacket)

        assertFalse(clientPacket.result.isAllowed)
        assertFalse(serverPacket.result.isAllowed)
    }

    @Test
    fun `dialogue channel blocks client and server supplied packets`() {
        val bridge = RecordingPlayerChatStyleBridge(channel = DialogueAppearanceEnvironment.CHANNEL)
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready()),
                FakeClientFactory(),
                dialogueStyleBridge = bridge,
            )
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val server =
            Proxy.newProxyInstance(
                ServerConnection::class.java.classLoader,
                arrayOf(ServerConnection::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args?.singleOrNull()
                    "hashCode" -> 1
                    else -> defaultValue(method.returnType)
                }
            } as ServerConnection

        val clientPacket = PluginMessageEvent(online, server, bridge.identifier, byteArrayOf(1))
        val serverPacket = PluginMessageEvent(server, online, bridge.identifier, byteArrayOf(1))
        plugin.onPluginMessage(clientPacket)
        plugin.onPluginMessage(serverPacket)

        assertFalse(clientPacket.result.isAllowed)
        assertFalse(serverPacket.result.isAllowed)
    }

    // Break caught: sending outside the client's configuration state can bypass the configured
    // prompt screen.
    @Test
    fun `resourcepacks are sent while Velocity holds the client in configuration`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val sent = mutableListOf<ResourcePackRequest>()
        val plugin = plugin(gateway, clients, sender = PackSender { _, request -> sent += request })
        plugin.onInitialize(ProxyInitializeEvent())
        clients.created.single().emit(readyState(initial, snapshot(initial)))

        fireSubscribed(plugin, PostLoginEvent(online))
        assertEquals(0, sent.size)

        fireSubscribed(plugin, ServerPostConnectEvent(online, null))
        assertEquals(0, sent.size)

        fireSubscribed(plugin, PlayerConfigurationEvent(online, null))
        assertEquals(1, sent.size)
    }

    // Break caught: returning from PlayerConfigurationEvent before the pack response closes the
    // client's prompt immediately and continues login without downloading the pack.
    @Test
    fun `configuration event resumes only after the resourcepack reaches a terminal status`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val plugin = plugin(gateway, clients, events = events)
        plugin.onInitialize(ProxyInitializeEvent())
        val snapshot = snapshot(initial)
        clients.created.single().emit(readyState(initial, snapshot))

        val task =
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
        var resumed = false
        task.execute(
            object : Continuation {
                override fun resume() {
                    resumed = true
                }

                override fun resumeWithException(exception: Throwable) {
                    throw exception
                }
            }
        )
        val listener = events.registered.single().second as ResourcePackStatusListener
        listener.onStatus(
            PlayerResourcePackStatusEvent(
                online,
                snapshot.packs.single().uuid,
                PlayerResourcePackStatusEvent.Status.ACCEPTED,
                null,
            )
        )
        assertFalse(resumed)

        listener.onStatus(
            PlayerResourcePackStatusEvent(
                online,
                snapshot.packs.single().uuid,
                PlayerResourcePackStatusEvent.Status.SUCCESSFUL,
                null,
            )
        )
        assertTrue(resumed)
    }

    @Test
    fun pendingPackOwnershipSurvivesHistoryPressure() {
        val configured = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                events = events,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            val pending = player(UUID(0, 0).toString())
            val pendingContinuation = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(pending, null)))
                .execute(pendingContinuation)
            repeat(4097) { index ->
                val historical = player(UUID(0, index + 1L).toString())
                val continuation = RecordingContinuation()
                requireNotNull(
                        plugin.onPlayerConfiguration(PlayerConfigurationEvent(historical, null))
                    )
                    .execute(continuation)
                terminalStatus(events, historical)
                assertEquals(1, continuation.resumes)
            }
            assertEquals(0, pendingContinuation.resumes)
            terminalStatus(events, pending)
            assertEquals(1, pendingContinuation.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun activePackLimitRejectsNewAdmissionWithoutEvictingExisting() {
        val configured = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val sent = mutableListOf<Player>()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                events = events,
                sender = PackSender { player, _ -> sent += player },
                maxActivePacks = 2,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            val secondPack = UUID(1, 2)
            clients.created
                .single()
                .emit(
                    readyState(
                        configured,
                        snapshot(
                            configured,
                            packs =
                                listOf(resolvedPack(), resolvedPack(order = 2, uuid = secondPack)),
                        ),
                    )
                )
            val existing = player(UUID(0, 1).toString())
            val continuation = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(existing, null)))
                .execute(continuation)
            val rejections = mutableListOf<String>()
            val rejected = player(UUID(0, 2).toString(), disconnectMessage = { rejections += it })
            assertNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(rejected, null)))
            assertTrue(rejections.single().contains("proxy is busy"))
            assertEquals(listOf(existing), sent)
            terminalStatus(events, existing)
            assertEquals(0, continuation.resumes)
            packStatus(
                events,
                existing,
                PlayerResourcePackStatusEvent.Status.SUCCESSFUL,
                secondPack,
            )
            assertEquals(1, continuation.resumes)
            assertNotNull(
                plugin.onPlayerConfiguration(
                    PlayerConfigurationEvent(player(UUID(0, 3).toString()), null)
                )
            )
            assertEquals(2, sent.size)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun `download deadline starts after the snapshot and disconnects before releasing configuration`() {
        val configured = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val download = FakeAdmissionDeadline()
        val snapshotDeadline = FakeSnapshotDeadline()
        val continuation = RecordingContinuation()
        val messages = mutableListOf<String>()
        val online =
            player(
                UUID(0, 1).toString(),
                locale = java.util.Locale.GERMAN,
                disconnectMessage = {
                    assertEquals(0, continuation.resumes)
                    messages += it
                },
            )
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                deadline = snapshotDeadline,
                downloadDeadline = download,
                events = events,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
                .execute(continuation)
            assertTrue(download.entries.isEmpty())
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            assertTrue(snapshotDeadline.entries.single().cancelled)
            snapshotDeadline.invoke()
            packStatus(events, online, PlayerResourcePackStatusEvent.Status.DOWNLOADED)
            download.advanceBy(179)
            assertTrue(messages.isEmpty())
            assertEquals(0, continuation.resumes)
            download.advanceBy(1)
            assertTrue(messages.single().contains("nicht rechtzeitig geladen"))
            assertEquals(1, continuation.resumes)
            terminalStatus(events, online)
            assertEquals(1, continuation.resumes)
            assertEquals(1, messages.size)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun `cached inline confirmation completes admission and cancels its download deadline`() {
        val configured = settings().copy(downloadTimeoutSeconds = 12)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val download = FakeAdmissionDeadline()
        val sent = mutableListOf<Player>()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                events = events,
                downloadDeadline = download,
                maxActivePacks = 1,
                sender =
                    PackSender { player, _ ->
                        sent += player
                        if (sent.size == 1) terminalStatus(events, player)
                    },
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            assertNull(
                plugin.onPlayerConfiguration(
                    PlayerConfigurationEvent(player(UUID(0, 1).toString()), null)
                )
            )
            assertTrue(download.entries.isEmpty())
            val completion = RecordingContinuation()
            requireNotNull(
                    plugin.onPlayerConfiguration(
                        PlayerConfigurationEvent(player(UUID(0, 2).toString()), null)
                    )
                )
                .execute(completion)
            download.advanceBy(11)
            assertEquals(0, completion.resumes)
            download.advanceBy(1)
            assertEquals(1, completion.resumes)
            assertEquals(2, sent.size)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun `required decline and download failure disconnect before releasing configuration`() {
        for (status in
            listOf(
                PlayerResourcePackStatusEvent.Status.DECLINED,
                PlayerResourcePackStatusEvent.Status.FAILED_DOWNLOAD,
            )) {
            val configured = settings()
            val clients = FakeClientFactory()
            val events = FakeEventRegistry()
            val download = FakeAdmissionDeadline()
            val continuation = RecordingContinuation()
            val messages = mutableListOf<String>()
            val online =
                player(
                    UUID(0, 1).toString(),
                    disconnectMessage = {
                        assertEquals(0, continuation.resumes)
                        messages += it
                    },
                )
            val plugin =
                plugin(
                    FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                    clients,
                    events = events,
                    downloadDeadline = download,
                    maxActivePacks = 1,
                )
            plugin.onInitialize(ProxyInitializeEvent())
            try {
                clients.created.single().emit(readyState(configured, snapshot(configured)))
                requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
                    .execute(continuation)
                packStatus(events, online, status)
                assertTrue(messages.single().contains("required resource packs"))
                assertEquals(1, continuation.resumes)
                assertTrue(download.entries.single().cancelled)
                terminalStatus(events, online)
                assertEquals(1, messages.size)
            } finally {
                plugin.onShutdown(ProxyShutdownEvent())
            }
        }
    }

    @Test
    fun `snapshot waiting has an admission budget independent of active pack pairs`() {
        val configured = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val downloads = FakeAdmissionDeadline()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                events = events,
                downloadDeadline = downloads,
                maxActivePacks = 2,
                maxWaitingForSnapshot = 1,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            val pending = player(UUID(0, 1).toString())
            val continuation = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(pending, null)))
                .execute(continuation)
            val reasons = mutableListOf<String>()
            val rejected = player(UUID(0, 2).toString(), disconnectMessage = { reasons += it })
            assertNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(rejected, null)))
            assertTrue(reasons.single().contains("proxy is busy"))
            assertTrue(downloads.entries.isEmpty())
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            assertEquals(1, downloads.entries.size)
            val admitted = player(UUID(0, 3).toString())
            assertNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(admitted, null)))
            terminalStatus(events, pending)
            assertEquals(1, continuation.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun `replaced disconnected and stopped downloads cannot expire successor sessions`() {
        val configured = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val download = FakeAdmissionDeadline()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                events = events,
                downloadDeadline = download,
                maxActivePacks = 1,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            var kicks = 0
            fun connect(): Pair<Player, RecordingContinuation> {
                val online = player(UUID(0, 1).toString()) { kicks++ }
                val continuation = RecordingContinuation()
                requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
                    .execute(continuation)
                return online to continuation
            }
            val (old, oldWaiter) = connect()
            val (replacement, replacementWaiter) = connect()
            assertEquals(1, oldWaiter.resumes)
            assertTrue(download.entries[0].cancelled)
            download.entries[0].action()
            terminalStatus(events, old)
            assertEquals(0, replacementWaiter.resumes)
            plugin.onDisconnect(
                DisconnectEvent(replacement, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN)
            )
            assertTrue(download.entries[1].cancelled)
            assertEquals(1, replacementWaiter.resumes)
            val (_, lastWaiter) = connect()
            download.entries[1].action()
            assertEquals(0, lastWaiter.resumes)
            plugin.onShutdown(ProxyShutdownEvent())
            assertTrue(download.entries[2].cancelled)
            download.entries[2].action()
            assertEquals(0, kicks)
            assertEquals(1, lastWaiter.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun `expired optional switch keeps its pack budget until disconnect`() {
        val configured = settings(required = false).copy(downloadTimeoutSeconds = 12)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val download = FakeAdmissionDeadline()
        val log = FakeResourcePackLog()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                events = events,
                log = log,
                downloadDeadline = download,
                maxActivePacks = 1,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            val client = clients.created.single()
            client.emit(readyState(configured, snapshot(configured)))
            val first = player(UUID(0, 1).toString())
            assertNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(first, null)))
            terminalStatus(events, first)
            val switchPack = UUID(1, 2)
            client.emit(
                readyState(
                    configured,
                    snapshot(
                        configured,
                        sequence = 2,
                        packs = listOf(resolvedPack(uuid = switchPack)),
                    ),
                )
            )
            plugin.onServerPostConnect(ServerPostConnectEvent(first, previousServer()))
            assertNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(first, null)))
            val rejected = player(UUID(0, 2).toString())
            assertNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(rejected, null)))
            assertEquals(2, plugin.runtimeStatus().requested)
            download.advanceBy(12)
            val messages = log.messages.size
            packStatus(events, first, PlayerResourcePackStatusEvent.Status.SUCCESSFUL, switchPack)
            assertEquals(messages, log.messages.size)
            assertNull(
                plugin.onPlayerConfiguration(
                    PlayerConfigurationEvent(player(UUID(0, 3).toString()), null)
                )
            )
            plugin.onDisconnect(
                DisconnectEvent(first, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN)
            )
            assertNotNull(
                plugin.onPlayerConfiguration(
                    PlayerConfigurationEvent(player(UUID(0, 3).toString()), null)
                )
            )
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun expiredOptionalPackIdCannotConfirmRequiredReoffer() {
        val optional = settings(required = false).copy(downloadTimeoutSeconds = 12)
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), optional)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val download = FakeAdmissionDeadline()
        val sent = mutableListOf<Player>()
        var kicks = 0
        val old = player(UUID(0, 1).toString()) { kicks++ }
        val plugin =
            plugin(
                gateway,
                clients,
                events = events,
                downloadDeadline = download,
                sender = PackSender { player, _ -> sent += player },
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            val client = clients.created.single()
            client.emit(readyState(optional, snapshot(optional)))
            val first = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null)))
                .execute(first)
            download.advanceBy(12)
            assertEquals(1, first.resumes)
            assertEquals(0, kicks)

            val required = optional.copy(required = true)
            gateway.emit(required)
            client.emit(readyState(required, snapshot(required, sequence = 2)))
            val unsafe = RecordingContinuation()
            plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null))?.execute(unsafe)
            terminalStatus(events, old)
            assertEquals(
                0,
                unsafe.resumes,
                "An old terminal status cannot confirm a required reoffer",
            )
            assertEquals(1, kicks)
            assertEquals(listOf(old), sent)

            val replacement = player(old.uniqueId.toString())
            val current = RecordingContinuation()
            requireNotNull(
                    plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null))
                )
                .execute(current)
            terminalStatus(events, old)
            assertEquals(0, current.resumes)
            terminalStatus(events, replacement)
            assertEquals(1, current.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun liveOptionalSwitchCannotReleaseNewRequiredConfiguration() {
        val optional = settings(required = false)
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), optional)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        var kicks = 0
        val old = player(UUID(0, 1).toString()) { kicks++ }
        val plugin = plugin(gateway, clients, events = events)
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            val client = clients.created.single()
            client.emit(readyState(optional, snapshot(optional)))
            assertNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null)))
            terminalStatus(events, old)
            client.emit(readyState(optional, snapshot(optional, sequence = 2)))
            plugin.onServerPostConnect(ServerPostConnectEvent(old, previousServer()))
            assertEquals(2, plugin.runtimeStatus().requested)

            val required = optional.copy(required = true)
            gateway.emit(required)
            client.emit(readyState(required, snapshot(required, sequence = 3)))
            assertNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null)))
            assertEquals(
                1,
                kicks,
                "Required configuration must end explicitly if its offer is ambiguous",
            )
            assertEquals(2, plugin.runtimeStatus().requested)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun expiredRequiredSwitchDisconnectsBeforeAnotherConfiguration() {
        val required = settings().copy(downloadTimeoutSeconds = 12)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val download = FakeAdmissionDeadline()
        val messages = mutableListOf<String>()
        val old = player(UUID(0, 1).toString(), disconnectMessage = { messages += it })
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), required),
                clients,
                events = events,
                downloadDeadline = download,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            val client = clients.created.single()
            client.emit(readyState(required, snapshot(required)))
            assertNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null)))
            terminalStatus(events, old)
            client.emit(readyState(required, snapshot(required, sequence = 2)))
            plugin.onServerPostConnect(ServerPostConnectEvent(old, previousServer()))
            assertEquals(2, plugin.runtimeStatus().requested)
            download.advanceBy(12)
            plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null))
            assertEquals(1, messages.size)
            assertTrue(messages.single().contains("did not load in time"))
            assertEquals(2, plugin.runtimeStatus().requested)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun failedDisconnectIsRetriedWithoutLettingRequiredConfigurationContinue() {
        val configured = settings().copy(downloadTimeoutSeconds = 12)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val download = FakeAdmissionDeadline()
        val messages = mutableListOf<String>()
        var attempts = 0
        val old =
            player(UUID(0, 1).toString(), disconnectMessage = { messages += it }) {
                if (++attempts == 1) error("disconnect failed before enqueue")
            }
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                events = events,
                downloadDeadline = download,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            val original = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null)))
                .execute(original)
            download.advanceBy(12)
            val retry = RecordingContinuation()
            val retryTask = plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null))
            assertNotNull(retryTask, "A failed disconnect must not admit another configuration")
            retryTask.execute(retry)
            assertEquals(2, attempts)
            assertEquals(1, messages.size)
            assertEquals(0, retry.resumes)
            assertEquals(0, original.resumes)
            val duplicate = RecordingContinuation()
            repeat(3) {
                requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null)))
                    .execute(duplicate)
            }
            assertEquals(2, attempts)
            assertEquals(0, duplicate.resumes)
            terminalStatus(events, old)
            assertEquals(0, retry.resumes)
            assertEquals(1, plugin.runtimeStatus().requested)

            plugin.onDisconnect(DisconnectEvent(old, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
            assertEquals(1, original.resumes)
            assertEquals(1, retry.resumes)
            assertEquals(0, duplicate.resumes)
            val successor = RecordingContinuation()
            val replacement = player(old.uniqueId.toString())
            requireNotNull(
                    plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null))
                )
                .execute(successor)
            terminalStatus(events, replacement)
            assertEquals(1, successor.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun replacedPlayerDisconnectCompletesOnlyTheOldPhysicalConfiguration() {
        val configured = settings().copy(downloadTimeoutSeconds = 12)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val download = FakeAdmissionDeadline()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                events = events,
                downloadDeadline = download,
            )
        var attempts = 0
        var oldActive = true
        val old =
            player(UUID(0, 1).toString(), active = { oldActive }) {
                if (++attempts == 1) error("disconnect failed before enqueue")
            }
        val replacement = player(old.uniqueId.toString())
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            val original = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null)))
                .execute(original)
            download.advanceBy(12)
            val attached = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null)))
                .execute(attached)
            assertEquals(2, attempts)

            val successor = RecordingContinuation()
            requireNotNull(
                    plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null))
                )
                .execute(successor)
            terminalStatus(events, old)
            assertEquals(0, original.resumes)
            assertEquals(0, attached.resumes)
            assertEquals(0, successor.resumes)

            oldActive = false
            repeat(2) {
                plugin.onDisconnect(
                    DisconnectEvent(old, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN)
                )
                terminalStatus(events, old)
            }
            assertEquals(1, original.resumes)
            assertEquals(1, attached.resumes)
            assertNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null)))
            assertEquals(2, plugin.runtimeStatus().requested)
            assertEquals(0, successor.resumes)
            terminalStatus(events, replacement)
            assertEquals(1, successor.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun saturatedDisplacedDisconnectIndexRejectsTheNewAdmissionWithoutDroppingOldWaits() {
        val configured = settings().copy(downloadTimeoutSeconds = 12)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val download = FakeAdmissionDeadline()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                events = events,
                downloadDeadline = download,
                maxDisplacedDisconnects = 1,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        fun configure(player: Player): RecordingContinuation =
            RecordingContinuation().also {
                requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(player, null)))
                    .execute(it)
            }
        fun closingPlayer(id: UUID): Player {
            var attempts = 0
            return player(id.toString()) {
                if (++attempts == 1) error("disconnect failed before enqueue")
            }
        }
        try {
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            val first = closingPlayer(UUID(0, 1))
            val firstOriginal = configure(first)
            download.advanceBy(12)
            val firstAttached = configure(first)
            val firstSuccessor = player(first.uniqueId.toString())
            val successorWait = configure(firstSuccessor)
            terminalStatus(events, firstSuccessor)
            assertEquals(1, successorWait.resumes)

            val second = closingPlayer(UUID(0, 2))
            val secondOriginal = configure(second)
            download.advanceBy(12)
            val secondAttached = configure(second)
            val refusal = mutableListOf<String>()
            val refused = player(second.uniqueId.toString(), disconnectMessage = { refusal += it })
            assertNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(refused, null)))
            assertTrue(refusal.single().contains("proxy is busy"))
            assertEquals(3, plugin.runtimeStatus().requested)
            plugin.onDisconnect(
                DisconnectEvent(refused, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN)
            )
            assertEquals(0, firstOriginal.resumes)
            assertEquals(0, firstAttached.resumes)
            assertEquals(0, secondOriginal.resumes)
            assertEquals(0, secondAttached.resumes)

            plugin.onDisconnect(
                DisconnectEvent(first, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN)
            )
            assertEquals(1, firstOriginal.resumes)
            assertEquals(1, firstAttached.resumes)
            val replacement = player(second.uniqueId.toString())
            val replacementWait = configure(replacement)
            terminalStatus(events, second)
            assertEquals(0, replacementWait.resumes)
            plugin.onDisconnect(
                DisconnectEvent(second, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN)
            )
            assertEquals(1, secondOriginal.resumes)
            assertEquals(1, secondAttached.resumes)
            assertEquals(0, replacementWait.resumes)
            terminalStatus(events, replacement)
            assertEquals(1, replacementWait.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun failedDisconnectRetryKeepsConfigurationClosedWithoutMoreAttempts() {
        val configured = settings().copy(downloadTimeoutSeconds = 12)
        val clients = FakeClientFactory()
        val download = FakeAdmissionDeadline()
        var attempts = 0
        val online =
            player(UUID(0, 1).toString()) {
                attempts++
                error("disconnect failed before enqueue")
            }
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                downloadDeadline = download,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            val original = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
                .execute(original)
            download.advanceBy(12)

            val retry = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
                .execute(retry)
            download.advanceBy(360)
            assertEquals(2, attempts)
            assertEquals(0, original.resumes)
            assertEquals(0, retry.resumes)
            plugin.onDisconnect(
                DisconnectEvent(online, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN)
            )
            assertEquals(1, original.resumes)
            assertEquals(1, retry.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun failedDisconnectMessageRenderingUsesClientTranslation() {
        val configured = settings().copy(downloadTimeoutSeconds = 12)
        val clients = FakeClientFactory()
        val download = FakeAdmissionDeadline()
        val continuation = RecordingContinuation()
        val messages = mutableListOf<String>()
        val online =
            player(
                UUID(0, 1).toString(),
                localeLookup = { error("locale lookup failed") },
                disconnectMessage = { messages += it },
            ) {
                assertEquals(0, continuation.resumes)
            }
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                downloadDeadline = download,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
                .execute(continuation)
            download.advanceBy(12)
            assertEquals(listOf("disconnect.disconnected"), messages)
            assertEquals(1, continuation.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    @Test
    fun snapshotDeadlineCannotAbortAnAlreadyReservedOffer() {
        val configured = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val snapshotDeadline = FakeSnapshotDeadline()
        val download = FakeAdmissionDeadline()
        var kicks = 0
        val online = player(UUID(0, 1).toString()) { kicks++ }
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), configured),
                clients,
                deadline = snapshotDeadline,
                downloadDeadline = download,
                events = events,
                sender = PackSender { _, _ -> snapshotDeadline.invoke() },
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            val continuation = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
                .execute(continuation)
            clients.created.single().emit(readyState(configured, snapshot(configured)))
            assertEquals(0, kicks)
            assertEquals(0, continuation.resumes)
            assertTrue(snapshotDeadline.entries.single().cancelled)
            assertEquals(1, download.entries.size)
            terminalStatus(events, online)
            assertEquals(1, continuation.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    // Break caught: degraded NOT_READY must not manufacture defaults or start CDN I/O.
    @Test
    fun `not ready registers exact scope without reading defaults or creating a client`() {
        val gateway =
            FakeConfigGateway(ConfigRegistrationResult.notReady("token=top-secret offline"))
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val log = FakeResourcePackLog()
        val plugin = plugin(gateway, clients, events = events, log = log)

        plugin.onInitialize(ProxyInitializeEvent())

        assertEquals(
            Registration("network", "stage", ConfigStartupMode.DEGRADED),
            gateway.registration,
        )
        assertEquals(1, gateway.currentReads)
        assertEquals(0, clients.created.size)
        assertTrue(gateway.subscribed)
        assertEquals(1, events.registered.size)
        assertFalse(log.messages.joinToString().contains("top-secret"))
        assertTrue(log.messages.single().contains("reason=unknown_failure"))
        assertNull(plugin.runtimeStatus().currentFingerprint)
    }

    // Break caught: Stage can register the approved Stable static default after selecting Edge,
    // or later config reads can switch to a second definition instance.
    @Test
    fun `edge bootstrap registers and observes one edge definition in the stage scope`() {
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready())
        val plugin =
            GroundsResourcePacksPlugin(
                Files.createTempDirectory("resourcepacks-plugin-test"),
                {
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "RESOURCE_PACK_DEFAULT_CHANNEL" to "edge",
                    )
                },
                gateway,
                FakeClientFactory(),
                PackSender { _, _ -> },
                FakeEventRegistry(),
                FakeResourcePackLog(),
            )

        plugin.onInitialize(ProxyInitializeEvent())

        assertEquals(1, gateway.registrations)
        assertEquals(
            Registration("network", "stage", ConfigStartupMode.DEGRADED),
            gateway.registration,
        )
        assertEquals("edge", gateway.registeredDefinition!!.defaultValue.source.channel)
        assertSame(gateway.registeredDefinition, gateway.observedDefinition)
    }

    // Break caught: a malformed deployment variable can partially initialize listeners or CDN
    // client state before refusing an unsafe default.
    @Test
    fun `invalid bootstrap channel fails before registration listener installation or client creation`() {
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready())
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val plugin =
            GroundsResourcePacksPlugin(
                Files.createTempDirectory("resourcepacks-plugin-test"),
                {
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "RESOURCE_PACK_DEFAULT_CHANNEL" to "EDGE",
                    )
                },
                gateway,
                clients,
                PackSender { _, _ -> },
                events,
                FakeResourcePackLog(),
            )

        assertFailsWith<IllegalArgumentException> { plugin.onInitialize(ProxyInitializeEvent()) }

        assertNull(gateway.registration)
        assertFalse(gateway.subscribed)
        assertEquals(emptyList(), events.registered)
        assertEquals(emptyList(), clients.created)
    }

    // Break caught: NOT_READY can become valid after register returns but before callback
    // installation, leaving no later notification to wake the plugin.
    @Test
    fun `not ready registration delivers a value that becomes current before subscription`() {
        val latest = settings(packSet = "latest")
        val backend =
            FakeResourcePackConfigBackend(
                initial = null,
                registrationResult =
                    ConfigRegistrationResult.notReady("bootstrap_failed_no_cached_snapshot"),
            )
        backend.becomeAvailableBeforeListenerInstallation(latest)
        val clients = FakeClientFactory()
        val log = FakeResourcePackLog()
        val plugin =
            GroundsResourcePacksPlugin(
                Files.createTempDirectory("resourcepacks-plugin-test"),
                { mapOf("GROUNDS_ENVIRONMENT" to "stage") },
                VelocityResourcePackConfigGateway(backend),
                clients,
                PackSender { _, _ -> },
                FakeEventRegistry(),
                log,
            )

        plugin.onInitialize(ProxyInitializeEvent())

        val client = clients.created.single()
        assertEquals(latest.toClientSource(), client.state().source)
        assertEquals(1, client.starts)
        assertEquals(emptyList(), client.reconfigurations)
        assertEquals(1, backend.currentReads)
        assertTrue(
            log.messages.contains(
                "Resource-pack configuration not ready (status=NOT_READY, " +
                    "reason=bootstrap_failed_no_cached_snapshot)"
            )
        )
    }

    // Break caught: probing after NOT_READY must treat only the manager's precise not-ready state
    // as an empty latest delivery and must not manufacture settings.
    @Test
    fun `genuinely unavailable manager remains inert after the serialized initial probe`() {
        val backend =
            FakeResourcePackConfigBackend(
                initial = null,
                registrationResult = ConfigRegistrationResult.notReady("bootstrap_unavailable"),
            )
        val clients = FakeClientFactory()
        val plugin =
            GroundsResourcePacksPlugin(
                Files.createTempDirectory("resourcepacks-plugin-test"),
                { mapOf("GROUNDS_ENVIRONMENT" to "stage") },
                VelocityResourcePackConfigGateway(backend),
                clients,
                PackSender { _, _ -> },
                FakeEventRegistry(),
                FakeResourcePackLog(),
            )

        plugin.onInitialize(ProxyInitializeEvent())

        assertEquals(1, backend.currentReads)
        assertEquals(emptyList(), clients.created)
        assertNull(plugin.runtimeStatus().currentFingerprint)
    }

    // Break caught: broad exception suppression can silently strand the plugin on real manager
    // failures that are not the documented not-ready state.
    @Test
    fun `unexpected latest config read failure is not swallowed`() {
        val backend =
            FakeResourcePackConfigBackend(
                initial = null,
                registrationResult = ConfigRegistrationResult.notReady("bootstrap_unavailable"),
            )
        backend.failCurrentRead(IllegalStateException("manager_corrupt"))
        val clients = FakeClientFactory()
        val plugin =
            GroundsResourcePacksPlugin(
                Files.createTempDirectory("resourcepacks-plugin-test"),
                { mapOf("GROUNDS_ENVIRONMENT" to "stage") },
                VelocityResourcePackConfigGateway(backend),
                clients,
                PackSender { _, _ -> },
                FakeEventRegistry(),
                FakeResourcePackLog(),
            )

        val failure =
            assertFailsWith<IllegalStateException> { plugin.onInitialize(ProxyInitializeEvent()) }

        assertEquals("manager_corrupt", failure.message)
        assertEquals(emptyList(), clients.created)
    }

    // Break caught: the first valid change after NOT_READY can otherwise leave the runtime inert.
    @Test
    fun `first valid change lazily creates and starts exactly one cached client`() {
        val gateway = FakeConfigGateway(ConfigRegistrationResult.notReady("bootstrap_unavailable"))
        val clients = FakeClientFactory()
        val directory =
            Files.createTempDirectory("resourcepacks-plugin-test").resolve("plugin-resourcepacks")
        val plugin = plugin(gateway, clients, directory = directory)
        plugin.onInitialize(ProxyInitializeEvent())

        gateway.emit(settings())
        gateway.emit(settings(prompt = "changed"))

        assertEquals(1, clients.created.size)
        assertTrue(Files.isDirectory(directory))
        assertEquals(directory.resolve("packset-cache"), clients.cacheDirectories.single())
        assertEquals(1, clients.created.single().starts)
        assertEquals(0, clients.created.single().reconfigurations.size)
    }

    // Break caught: URI(String) reports malformed escapes and whitespace with a checked
    // URISyntaxException rather than IllegalArgumentException.
    @Test
    fun `malformed base URI is rejected without aborting config delivery`() {
        val malformed =
            settings()
                .copy(source = settings().source.copy(baseUrl = "https://assets.example.test/%zz"))
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), malformed)
        val clients = FakeClientFactory()
        val log = FakeResourcePackLog()
        val plugin = plugin(gateway, clients, log = log)

        plugin.onInitialize(ProxyInitializeEvent())

        assertEquals(emptyList(), clients.created)
        assertEquals(
            listOf("Resource-pack settings rejected (reason=invalid_settings)"),
            log.messages,
        )
    }

    // Break caught: ordinary settings changes must not reconstruct the HTTP client.
    @Test
    fun `usable registration reconciles flags and reconfigures the same client on source change`() {
        val initial = settings(prompt = "first", required = true)
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val sent = mutableListOf<ResourcePackRequest>()
        val plugin =
            plugin(
                gateway,
                clients,
                online = listOf(online),
                sender = PackSender { _, request -> sent += request },
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()
        client.emit(readyState(initial, snapshot(initial)))
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))

        gateway.emit(initial.copy(prompt = "second"))
        gateway.emit(initial.copy(prompt = "second", required = false))
        gateway.emit(initial.copy(prompt = "second", required = false, enabled = false))
        gateway.emit(initial.copy(prompt = "second", required = false, enabled = true))
        val changedSource = settings(packSet = "next", prompt = "second", required = false)
        gateway.emit(changedSource)

        assertEquals(1, clients.created.size)
        assertSame(client, clients.created.single())
        assertEquals(listOf(changedSource.toClientSource()), client.reconfigurations)
        assertEquals(listOf(true), sent.map { it.required() })
        assertEquals(
            listOf("first"),
            sent.map { (it.prompt() as net.kyori.adventure.text.TextComponent).content() },
        )
    }

    // Break caught: an invalid live setting can replace the last valid state or trigger I/O.
    @Test
    fun `invalid settings change preserves the running source and records no client operation`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val log = FakeResourcePackLog()
        val plugin = plugin(gateway, clients, log = log)
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()

        gateway.emit(
            initial.copy(
                source =
                    initial.source.copy(
                        channel =
                            "edge\nAuthorization: Basic dXNlcjpwYXNz\n<body>private response</body>"
                    )
            )
        )

        assertEquals(0, client.reconfigurations.size)
        assertEquals(initial.toClientSource(), client.state().source)
        assertEquals(
            "Resource-pack settings rejected (reason=invalid_settings)",
            log.messages.last(),
        )
    }

    @Test
    fun `release pins reconfigure without broadcast and send only on genuine server switches`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val log = FakeResourcePackLog()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val sent = mutableListOf<ResourcePackRequest>()
        val plugin =
            plugin(
                gateway,
                clients,
                sender = PackSender { _, request -> sent += request },
                events = events,
                log = log,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()
        client.emit(readyState(initial, snapshot(initial)))
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        terminalStatus(events, online)
        sent.clear()

        val firstPin = settings(pin = ResourcePackSourcePinSettings(id = "v1.2.3"))
        gateway.emit(firstPin)
        client.emit(readyState(firstPin, releaseSnapshot(firstPin)))
        assertEquals(listOf(firstPin.toClientSource()), client.reconfigurations)
        assertEquals(emptyList(), sent)

        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        assertEquals(1, sent.size)
        assertTrue(log.messages.any { it.contains("source=release:v1.2.3") })

        val secondPin = settings(pin = ResourcePackSourcePinSettings(id = "v1.2.4"))
        gateway.emit(secondPin)
        client.emit(readyState(secondPin, releaseSnapshot(secondPin, "1.2.4")))
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        assertEquals(1, sent.size, "The pending offer still owns both pack IDs")
        sent.single().packs().forEach { pack ->
            packStatus(events, online, PlayerResourcePackStatusEvent.Status.SUCCESSFUL, pack.id())
        }
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        assertEquals(2, sent.size)

        val unpinned = settings().copy(source = settings().source.copy(channel = "edge"))
        gateway.emit(unpinned)
        client.emit(readyState(unpinned, snapshot(unpinned)))
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        assertEquals(3, sent.size)

        gateway.emit(settings(pin = ResourcePackSourcePinSettings(id = "not-a-release")))
        assertEquals(
            listOf(
                firstPin.toClientSource(),
                secondPin.toClientSource(),
                unpinned.toClientSource(),
            ),
            client.reconfigurations,
        )
        assertTrue(log.messages.last().contains("reason=invalid_settings"))
        assertFalse(log.messages.last().contains("not-a-release"))
    }

    @Test
    fun `long valid release pin is bounded in settings and transition diagnostics`() {
        val id = "v0.7.0+" + "a".repeat(512)
        val settings = settings(pin = ResourcePackSourcePinSettings(id = id))
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), settings)
        val clients = FakeClientFactory()
        val log = FakeResourcePackLog()
        val plugin = plugin(gateway, clients, log = log)

        plugin.onInitialize(ProxyInitializeEvent())
        val source = settings.toClientSource()
        assertEquals(id, (source.selection as PackSetSelection.Release).id)
        clients.created
            .single()
            .emit(PackSetClientState(source, null, null, PackSetClientStatus.UNAVAILABLE, null))

        val releaseSegments =
            log.messages.mapNotNull { message ->
                message
                    .substringAfter("source=release:", missingDelimiterValue = "")
                    .takeIf(String::isNotEmpty)
                    ?.let { "source=release:$it".substringBefore(",").substringBefore(")") }
            }
        assertEquals(2, releaseSegments.size)
        assertTrue(releaseSegments.all { it.length <= 138 && it.endsWith("...") })
        assertTrue(releaseSegments.none { it.contains(id) })
    }

    // Break caught: a delayed callback carrying an old payload can reconfigure the client back to
    // an obsolete source after a newer manager value is already current.
    @Test
    fun `delayed config callback resolves the latest manager value instead of its old payload`() {
        val initial = settings()
        val backend = FakeResourcePackConfigBackend(initial)
        val gateway = VelocityResourcePackConfigGateway(backend)
        val clients = FakeClientFactory()
        val plugin =
            GroundsResourcePacksPlugin(
                Files.createTempDirectory("resourcepacks-plugin-test"),
                { mapOf("GROUNDS_ENVIRONMENT" to "stage") },
                gateway,
                clients,
                PackSender { _, _ -> },
                FakeEventRegistry(),
                FakeResourcePackLog(),
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()
        val delayedOldSource = settings(packSet = "old-delayed")
        val latestSource = settings(packSet = "latest")

        val delayedCallback = backend.captureChange(delayedOldSource)
        backend.publishChange(latestSource)
        delayedCallback()

        assertEquals(listOf(latestSource.toClientSource()), client.reconfigurations)
    }

    // Break caught: initial current delivery can apply A after a callback for current B when it
    // does not share the callback delivery monitor.
    @Test
    fun `callback overtakes a paused initial read without allowing stale rollback`() {
        val initial = settings(packSet = "initial")
        val latest = settings(packSet = "latest")
        val backend = FakeResourcePackConfigBackend(initial)
        backend.pauseNextCurrentRead()
        val clients = FakeClientFactory()
        val plugin =
            GroundsResourcePacksPlugin(
                Files.createTempDirectory("resourcepacks-plugin-test"),
                { mapOf("GROUNDS_ENVIRONMENT" to "stage") },
                VelocityResourcePackConfigGateway(backend),
                clients,
                PackSender { _, _ -> },
                FakeEventRegistry(),
                FakeResourcePackLog(),
            )
        val executor = Executors.newFixedThreadPool(2)
        try {
            val initialize = executor.submit { plugin.onInitialize(ProxyInitializeEvent()) }
            assertTrue(backend.currentReadEntered.await(1, TimeUnit.SECONDS))
            val callbackStarted = CountDownLatch(1)
            val callback =
                executor.submit {
                    callbackStarted.countDown()
                    backend.publishChange(latest)
                }
            assertTrue(callbackStarted.await(1, TimeUnit.SECONDS))
            callback.get(1, TimeUnit.SECONDS)
            assertEquals(latest.toClientSource(), clients.created.single().state().source)

            backend.releaseCurrentRead.countDown()
            initialize.get(1, TimeUnit.SECONDS)
        } finally {
            backend.releaseCurrentRead.countDown()
            executor.shutdownNow()
        }

        assertEquals(emptyList(), clients.created.single().reconfigurations)
    }

    // Break caught: when a callback applies B during subscription, a later independent initial
    // read can still create or reconfigure the client with stale A.
    @Test
    fun `callback delivery before initial delivery keeps the callback value current`() {
        val initial = settings(packSet = "initial")
        val latest = settings(packSet = "latest")
        val backend = FakeResourcePackConfigBackend(initial)
        backend.publishDuringSubscription(latest)
        val clients = FakeClientFactory()
        val plugin =
            GroundsResourcePacksPlugin(
                Files.createTempDirectory("resourcepacks-plugin-test"),
                { mapOf("GROUNDS_ENVIRONMENT" to "stage") },
                VelocityResourcePackConfigGateway(backend),
                clients,
                PackSender { _, _ -> },
                FakeEventRegistry(),
                FakeResourcePackLog(),
            )

        plugin.onInitialize(ProxyInitializeEvent())

        val client = clients.created.single()
        assertEquals(latest.toClientSource(), client.state().source)
        assertEquals(emptyList(), client.reconfigurations)
    }

    // Break caught: shutdown can leak config/client/status listeners or accept late callbacks.
    @Test
    fun `shutdown closes client and listeners and ignores later config changes`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val plugin = plugin(gateway, clients, events = events)
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()

        plugin.onShutdown(ProxyShutdownEvent())
        gateway.emit(settings(packSet = "late"))

        assertTrue(client.closed)
        assertTrue(client.listenerClosed)
        assertTrue(gateway.listenerClosed)
        assertEquals(events.registered, events.unregistered)
        assertEquals(0, client.reconfigurations.size)
        assertEquals(PackSetClientStatus.CLOSED, plugin.runtimeStatus().clientStatus)
    }

    // Break caught: runtime diagnostics can expose raw errors or omit delivery/status counters.
    @Test
    fun `runtime status snapshots client fingerprints safe errors and counters`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val log = FakeResourcePackLog()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val plugin =
            plugin(
                gateway,
                clients,
                online = listOf(online),
                sender = PackSender { _, _ -> },
                events = events,
                log = log,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val fallback = snapshot(initial)
        clients.created
            .single()
            .emit(degradedState(initial, fallback).copy(lastError = "token=do-not-log offline"))
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        val statusListener = events.registered.single().second as ResourcePackStatusListener
        statusListener.onStatus(
            PlayerResourcePackStatusEvent(
                online,
                fallback.packs.single().uuid,
                PlayerResourcePackStatusEvent.Status.ACCEPTED,
                null,
            )
        )
        statusListener.onStatus(
            PlayerResourcePackStatusEvent(
                online,
                fallback.packs.single().uuid,
                PlayerResourcePackStatusEvent.Status.FAILED_DOWNLOAD,
                null,
            )
        )

        val status = plugin.runtimeStatus()
        assertEquals(PackSetClientStatus.DEGRADED, status.clientStatus)
        assertNull(status.currentFingerprint)
        assertEquals(fallback.fingerprint, status.fallbackFingerprint)
        assertEquals("unknown_failure", status.lastError)
        assertEquals(1, status.requested)
        assertEquals(1, status.accepted)
        assertEquals(1, status.failed)
        assertFalse(log.messages.joinToString().contains("do-not-log"))
        assertTrue(log.messages.any { it.contains("reason=unknown_failure") })
    }

    // Break caught: a late status for an already-sent pack can be attributed to the newly current
    // target after a source reconfiguration.
    @Test
    fun `late pack status retains the target active when that pack was sent`() {
        val initial = settings(packSet = "old")
        val changed = settings(packSet = "new")
        val oldPack = resolvedPack(uuid = UUID.fromString("11111111-1111-1111-1111-111111111111"))
        val newPack = resolvedPack(uuid = UUID.fromString("22222222-2222-2222-2222-222222222222"))
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val log = FakeResourcePackLog()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val plugin =
            plugin(
                gateway,
                clients,
                online = listOf(online),
                sender = PackSender { _, _ -> },
                events = events,
                log = log,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()
        client.emit(readyState(initial, snapshot(initial, sequence = 1, packs = listOf(oldPack))))
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        val listener = events.registered.single().second as ResourcePackStatusListener
        gateway.emit(changed)
        client.emit(readyState(changed, snapshot(changed, sequence = 2, packs = listOf(newPack))))
        listener.onStatus(
            PlayerResourcePackStatusEvent(
                online,
                oldPack.uuid,
                PlayerResourcePackStatusEvent.Status.DOWNLOADED,
                null,
            )
        )

        assertTrue(log.messages.last().contains("targetId=v1.0.1"))
        assertFalse(log.messages.last().contains("targetId=v1.0.2"))
    }

    // Break caught: when two overlapping requests reuse a pack UUID, a late event for A can be
    // falsely attributed to B even though Velocity exposes no request identity.
    @Test
    fun `same pack uuid across targets makes late status attribution unknown`() {
        val initial = settings(packSet = "old")
        val changed = settings(packSet = "new")
        val samePack = resolvedPack(uuid = UUID.fromString("11111111-1111-1111-1111-111111111111"))
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val log = FakeResourcePackLog()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val plugin =
            plugin(
                gateway,
                clients,
                online = listOf(online),
                sender = PackSender { _, _ -> },
                events = events,
                log = log,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()
        client.emit(readyState(initial, snapshot(initial, sequence = 1, packs = listOf(samePack))))
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        val listener = events.registered.single().second as ResourcePackStatusListener
        listener.onStatus(
            PlayerResourcePackStatusEvent(
                online,
                samePack.uuid,
                PlayerResourcePackStatusEvent.Status.SUCCESSFUL,
                null,
            )
        )
        gateway.emit(changed)
        client.emit(readyState(changed, snapshot(changed, sequence = 2, packs = listOf(samePack))))
        val previous =
            Proxy.newProxyInstance(
                com.velocitypowered.api.proxy.server.RegisteredServer::class.java.classLoader,
                arrayOf(com.velocitypowered.api.proxy.server.RegisteredServer::class.java),
            ) { _, method, _ ->
                defaultValue(method.returnType)
            } as com.velocitypowered.api.proxy.server.RegisteredServer
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previous))
        listener.onStatus(
            PlayerResourcePackStatusEvent(
                online,
                samePack.uuid,
                PlayerResourcePackStatusEvent.Status.SUCCESSFUL,
                null,
            )
        )

        assertTrue(log.messages.last().contains("targetId=unknown"))
        assertFalse(log.messages.last().contains("targetId=v1.0.1"))
        assertFalse(log.messages.last().contains("targetId=v1.0.2"))
    }

    // Break caught: ignoring STARTING hides the subsequent READY transition after reconfigure.
    @Test
    fun `every ready transition is logged after an intermediate starting state`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val log = FakeResourcePackLog()
        val plugin = plugin(gateway, clients, log = log)
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()
        val first = snapshot(initial, sequence = 1)
        val second = snapshot(initial, sequence = 2)

        client.emit(readyState(initial, first))
        client.emit(
            PackSetClientState(
                initial.toClientSource(),
                null,
                first,
                PackSetClientStatus.STARTING,
                null,
            )
        )
        client.emit(readyState(initial, second))

        val transitions = log.messages.filter { it.contains("client transition") }
        assertEquals(2, transitions.size)
        assertTrue(transitions.first().contains(first.fingerprint))
        assertTrue(transitions.first().contains("source=channel:stable"))
        assertTrue(transitions.last().contains(second.fingerprint))
    }

    @Test
    fun `applied settings log the effective source channel`() {
        val edge = settings().copy(source = settings().source.copy(channel = "edge"))
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), edge)
        val clients = FakeClientFactory()
        val log = FakeResourcePackLog()
        val plugin = plugin(gateway, clients, log = log)

        plugin.onInitialize(ProxyInitializeEvent())

        assertTrue(log.messages.any { it.contains("settings applied (source=channel:edge") })
    }

    @Test
    fun `ready during deadline scheduling cancels snapshot timeout while download remains pending`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val deadline = FakeSnapshotDeadline()
        var disconnects = 0
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa") { disconnects++ }
        val sent = mutableListOf<ResourcePackRequest>()
        val plugin =
            plugin(
                gateway,
                clients,
                sender = PackSender { _, request -> sent += request },
                events = events,
                deadline = deadline,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()
        deadline.onSchedule = { client.emit(readyState(initial, snapshot(initial))) }

        val task =
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
        var resumed = false
        task.execute(
            object : Continuation {
                override fun resume() {
                    resumed = true
                }

                override fun resumeWithException(exception: Throwable) {
                    throw exception
                }
            }
        )
        assertEquals(1, sent.size)
        assertTrue(deadline.entries.single().cancelled)
        deadline.invoke()
        assertFalse(resumed)
        assertEquals(0, disconnects)
        terminalStatus(events, online)
        assertTrue(resumed)
        // The deadline is canceled while the terminal-status waiter remains the owner of resume.
    }

    @Test
    fun `snapshot expiry disconnects and releases configuration without late ready delivery`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val deadline = FakeSnapshotDeadline()
        var disconnects = 0
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa") { disconnects++ }
        val sent = mutableListOf<Player>()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                sender = PackSender { player, _ -> sent += player },
                deadline = deadline,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val continuation = RecordingContinuation()
        requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
            .execute(continuation)
        assertEquals(0, continuation.resumes)
        assertEquals(emptyList(), sent)

        deadline.invoke()
        assertEquals(1, disconnects)
        assertEquals(1, continuation.resumes)
        clients.created.single().emit(readyState(initial, snapshot(initial)))
        deadline.invoke()
        assertEquals(emptyList(), sent)
        assertEquals(1, disconnects)
        assertEquals(1, continuation.resumes)
    }

    @Test
    fun `disconnect and shutdown cancel pending snapshot and ignore late ready`() {
        for (shutdown in listOf(false, true)) {
            val initial = settings()
            val clients = FakeClientFactory()
            val deadline = FakeSnapshotDeadline()
            var disconnects = 0
            val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa") { disconnects++ }
            val sent = mutableListOf<Player>()
            val plugin =
                plugin(
                    FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                    clients,
                    sender = PackSender { player, _ -> sent += player },
                    deadline = deadline,
                )
            plugin.onInitialize(ProxyInitializeEvent())
            val client = clients.created.single()
            val lateCallback = client.captureListener()
            val continuation = RecordingContinuation()
            requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
                .execute(continuation)
            assertEquals(0, continuation.resumes)

            if (shutdown) plugin.onShutdown(ProxyShutdownEvent())
            else
                plugin.onDisconnect(
                    DisconnectEvent(online, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN)
                )
            assertTrue(deadline.entries.single().cancelled)
            assertEquals(1, continuation.resumes)
            lateCallback(readyState(initial, snapshot(initial)))
            deadline.invoke()
            assertEquals(emptyList(), sent)
            assertEquals(0, disconnects)
            assertEquals(1, continuation.resumes)
        }
    }

    @Test
    fun `replacement configuration survives canceled old timer and old player disconnect`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val deadline = FakeSnapshotDeadline()
        val events = FakeEventRegistry()
        var disconnects = 0
        val old = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa") { disconnects++ }
        val replacement = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa") { disconnects++ }
        val sent = mutableListOf<Player>()
        val registry = RecordingPlayerChatAppearanceRegistry()
        val bridge = RecordingPlayerChatStyleBridge()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                sender = PackSender { player, _ -> sent += player },
                events = events,
                deadline = deadline,
                environment =
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "CHAT_FONT_PACK_SHA1S" to "1".repeat(40),
                    ),
                appearanceProtocol = { ProtocolVersion.MINECRAFT_1_21_9 },
                platformLookup = ChatPlatformLookup { false },
                appearanceRegistry = registry,
                chatStyleBridge = bridge,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val query = requireNotNull(registry.query)
        val oldContinuation = RecordingContinuation()
        requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null)))
            .execute(oldContinuation)
        val replacementContinuation = RecordingContinuation()
        requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null)))
            .execute(replacementContinuation)
        assertEquals(1, oldContinuation.resumes)
        assertTrue(deadline.entries[0].cancelled)

        deadline.invoke(0)
        plugin.onDisconnect(DisconnectEvent(old, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        assertEquals(0, disconnects)
        assertEquals(0, replacementContinuation.resumes)
        clients.created
            .single()
            .emit(
                readyState(
                    initial,
                    snapshot(initial, packs = listOf(resolvedPack(role = "platform"))),
                )
            )
        assertEquals(listOf(replacement), sent)
        assertTrue(deadline.entries[1].cancelled)
        deadline.invoke(1)
        assertEquals(0, replacementContinuation.resumes)
        terminalStatus(events, old)
        assertFalse(query.appearanceOf(replacement.uniqueId).chatFontReady)
        assertEquals(0, disconnects)
        terminalStatus(events, replacement)
        assertEquals(1, replacementContinuation.resumes)
        assertTrue(query.appearanceOf(replacement.uniqueId).chatFontReady)
        val snapshotsBeforeOldDisconnect = bridge.snapshots.size
        plugin.onDisconnect(DisconnectEvent(old, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        assertTrue(query.appearanceOf(replacement.uniqueId).chatFontReady)
        assertEquals(snapshotsBeforeOldDisconnect, bridge.snapshots.size)
    }

    @Test
    fun `status admitted before replacement cannot restore old session readiness`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val registry = RecordingPlayerChatAppearanceRegistry()
        val old = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val replacement = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val eligibilityEntered = CountDownLatch(1)
        val releaseEligibility = CountDownLatch(1)
        val blockEligibility = AtomicBoolean(false)
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                events = events,
                environment =
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "CHAT_FONT_PACK_SHA1S" to "1".repeat(40),
                    ),
                appearanceProtocol = { ProtocolVersion.MINECRAFT_1_21_9 },
                platformLookup =
                    ChatPlatformLookup {
                        if (blockEligibility.compareAndSet(true, false)) {
                            eligibilityEntered.countDown()
                            assertTrue(releaseEligibility.await(1, TimeUnit.SECONDS))
                        }
                        false
                    },
                appearanceRegistry = registry,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        clients.created
            .single()
            .emit(
                readyState(
                    initial,
                    snapshot(initial, packs = listOf(resolvedPack(role = "platform"))),
                )
            )
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null))
        blockEligibility.set(true)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val oldStatus = executor.submit { terminalStatus(events, old) }
            assertTrue(eligibilityEntered.await(1, TimeUnit.SECONDS))
            val replacementStarted = CountDownLatch(1)
            val replacementLogin =
                executor.submit {
                    replacementStarted.countDown()
                    plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null))
                }
            assertTrue(replacementStarted.await(1, TimeUnit.SECONDS))
            releaseEligibility.countDown()
            oldStatus.get(1, TimeUnit.SECONDS)
            replacementLogin.get(1, TimeUnit.SECONDS)
        } finally {
            releaseEligibility.countDown()
            executor.shutdownNow()
        }

        val query = requireNotNull(registry.query)
        assertFalse(query.appearanceOf(replacement.uniqueId).chatFontReady)
        plugin.onDisconnect(DisconnectEvent(old, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        terminalStatus(events, old)
        assertFalse(query.appearanceOf(replacement.uniqueId).chatFontReady)
        terminalStatus(events, replacement)
        assertTrue(query.appearanceOf(replacement.uniqueId).chatFontReady)
    }

    @Test
    fun `throwing snapshot scheduler cleans configuration before late ready`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val deadline = FakeSnapshotDeadline().apply { throwOnSchedule = true }
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val sent = mutableListOf<Player>()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                sender = PackSender { player, _ -> sent += player },
                deadline = deadline,
            )
        plugin.onInitialize(ProxyInitializeEvent())

        assertFailsWith<IllegalStateException> {
            plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        }
        clients.created.single().emit(readyState(initial, snapshot(initial)))
        assertEquals(emptyList(), sent)
        deadline.throwOnSchedule = false
        assertNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
        val replacement = player(online.uniqueId.toString())
        val eventsTask = plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null))
        assertEquals(listOf(replacement), sent)
        assertTrue(eventsTask != null)
    }

    @Test
    fun `old scheduler exception cannot clear replacement configuration`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val deadline = FakeSnapshotDeadline()
        val events = FakeEventRegistry()
        val old = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val replacement = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val sent = mutableListOf<Player>()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                sender = PackSender { player, _ -> sent += player },
                events = events,
                deadline = deadline,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val continuation = RecordingContinuation()
        deadline.onSchedule = {
            deadline.onSchedule = null
            requireNotNull(
                    plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null))
                )
                .execute(continuation)
            error("old schedule failed after replacement")
        }
        assertFailsWith<IllegalStateException> {
            plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null))
        }
        assertFalse(deadline.entries[1].cancelled)
        assertEquals(0, continuation.resumes)
        deadline.invoke(0)
        clients.created.single().emit(readyState(initial, snapshot(initial)))
        assertEquals(listOf(replacement), sent)
        terminalStatus(events, replacement)
        assertEquals(1, continuation.resumes)
    }

    @Test
    fun `backend switches wait for terminal initial status then activate changed ready once`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val sent = mutableListOf<ResourcePackRequest>()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                sender = PackSender { _, request -> sent += request },
                events = events,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()
        client.emit(readyState(initial, snapshot(initial)))
        val continuation = RecordingContinuation()
        requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
            .execute(continuation)
        val previous =
            Proxy.newProxyInstance(
                com.velocitypowered.api.proxy.server.RegisteredServer::class.java.classLoader,
                arrayOf(com.velocitypowered.api.proxy.server.RegisteredServer::class.java),
            ) { _, method, _ ->
                defaultValue(method.returnType)
            } as com.velocitypowered.api.proxy.server.RegisteredServer
        client.emit(readyState(initial, snapshot(initial, sequence = 2)))
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previous))
        assertEquals(1, sent.size)
        assertEquals(0, continuation.resumes)
        terminalStatus(events, online)
        assertEquals(1, continuation.resumes)
        client.emit(readyState(initial, snapshot(initial, sequence = 3)))
        assertEquals(1, sent.size)
        plugin.onServerPostConnect(ServerPostConnectEvent(online, null))
        assertEquals(1, sent.size)
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previous))
        assertEquals(2, sent.size)
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previous))
        assertEquals(2, sent.size)
        assertEquals(1, continuation.resumes)
    }

    @Test
    fun `dialogue readiness follows exact loaded platform pack and revokes on replacement and decline`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val bridge = RecordingPlayerChatStyleBridge()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                events = events,
                environment =
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "DIALOGUE_PACK_SHA1" to "1".repeat(40),
                        "DIALOGUE_ASSET_PIN" to "a".repeat(64),
                    ),
                sidebarProtocol = { 777 },
                platformLookup = ChatPlatformLookup { false },
                dialogueStyleBridge = bridge,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()
        client.emit(
            readyState(initial, snapshot(initial, packs = listOf(resolvedPack(role = "platform"))))
        )
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        assertFalse(bridge.snapshots.last().second.ready)
        terminalStatus(events, online)
        assertTrue(bridge.snapshots.last().second.ready)
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        assertTrue(bridge.snapshots.last().second.ready)
        client.emit(
            readyState(
                initial,
                snapshot(initial, sequence = 2, packs = listOf(resolvedPack(role = "platform"))),
            )
        )
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        assertFalse(bridge.snapshots.last().second.ready)
        terminalStatus(events, online)
        assertTrue(bridge.snapshots.last().second.ready)
        packStatus(events, online, PlayerResourcePackStatusEvent.Status.DECLINED)
        assertFalse(bridge.snapshots.last().second.ready)
        terminalStatus(events, online)
        packStatus(events, online, PlayerResourcePackStatusEvent.Status.FAILED_DOWNLOAD)
        assertFalse(bridge.snapshots.last().second.ready)
        assertTrue(
            bridge.snapshots.zipWithNext().all { (a, b) -> b.second.revision > a.second.revision }
        )
        plugin.onShutdown(ProxyShutdownEvent())
    }

    @Test
    fun `disconnect cannot clear dialogue readiness established by a replacement connection`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val old = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val replacement = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val dialogue = RecordingPlayerChatStyleBridge()
        var onChatSend: () -> Unit = {}
        val chat =
            object : PlayerChatStyleBridge by NoopPlayerChatStyleBridge {
                override fun send(player: Player, snapshot: PlayerChatStyleSnapshot) = onChatSend()
            }
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                events = events,
                environment =
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "DIALOGUE_PACK_SHA1" to "1".repeat(40),
                        "DIALOGUE_ASSET_PIN" to "a".repeat(64),
                    ),
                sidebarProtocol = { 777 },
                platformLookup = ChatPlatformLookup { false },
                chatStyleBridge = chat,
                dialogueStyleBridge = dialogue,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        clients.created
            .single()
            .emit(
                readyState(
                    initial,
                    snapshot(initial, packs = listOf(resolvedPack(role = "platform"))),
                )
            )
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null))
        terminalStatus(events, old)
        assertTrue(dialogue.snapshots.last().second.ready)
        onChatSend = {
            onChatSend = {}
            plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null))
            terminalStatus(events, replacement)
        }
        plugin.onDisconnect(DisconnectEvent(old, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        plugin.onServerPostConnect(ServerPostConnectEvent(replacement, null))
        assertTrue(dialogue.snapshots.last().second.ready)
    }

    @Test
    fun `disconnect cannot clear sidebar readiness established by a replacement connection`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val old = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val replacement = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val sidebar = RecordingPlayerChatStyleBridge()
        var onChatSend: () -> Unit = {}
        val chat =
            object : PlayerChatStyleBridge by NoopPlayerChatStyleBridge {
                override fun send(player: Player, snapshot: PlayerChatStyleSnapshot) = onChatSend()
            }
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                events = events,
                environment =
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "SIDEBAR_FONT_PACK_SHA1S" to "1".repeat(40),
                    ),
                sidebarProtocol = { 777 },
                platformLookup = ChatPlatformLookup { false },
                chatStyleBridge = chat,
                sidebarStyleBridge = sidebar,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        clients.created
            .single()
            .emit(
                readyState(
                    initial,
                    snapshot(initial, packs = listOf(resolvedPack(role = "platform"))),
                )
            )
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(old, null))
        terminalStatus(events, old)
        assertTrue(sidebar.snapshots.last().second.ready)
        onChatSend = {
            onChatSend = {}
            plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null))
            terminalStatus(events, replacement)
        }
        plugin.onDisconnect(DisconnectEvent(old, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        plugin.onServerPostConnect(ServerPostConnectEvent(replacement, null))
        assertTrue(sidebar.snapshots.last().second.ready)
    }

    @Test
    fun `terminal status completes despite a chat style failure`() =
        styleFailure(terminal = true, chat = true)

    @Test
    fun `terminal status completes despite a sidebar style failure`() =
        styleFailure(terminal = true, chat = false)

    @Test
    fun `disconnect clears pending configuration despite a chat style failure`() =
        styleFailure(terminal = false, chat = true)

    @Test
    fun `disconnect clears pending configuration despite a sidebar style failure`() =
        styleFailure(terminal = false, chat = false)

    private fun styleFailure(terminal: Boolean, chat: Boolean) {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val deadline = FakeSnapshotDeadline()
        val original = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val replacement = player(original.uniqueId.toString())
        var failing = false
        val sentTo = mutableListOf<Player>()
        val expected = IllegalStateException("unexpected style failure")
        val bridge =
            object : PlayerChatStyleBridge by NoopPlayerChatStyleBridge {
                override fun send(player: Player, snapshot: PlayerChatStyleSnapshot) {
                    if (failing && player === original) throw expected
                }
            }
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                events = events,
                deadline = deadline,
                sender = PackSender { player, _ -> sentTo += player },
                chatStyleBridge = if (chat) bridge else NoopPlayerChatStyleBridge,
                sidebarStyleBridge = if (chat) NoopPlayerChatStyleBridge else bridge,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        try {
            fun configure(player: Player): RecordingContinuation {
                val continuation = RecordingContinuation()
                requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(player, null)))
                    .execute(continuation)
                return continuation
            }
            val packs = readyState(initial, snapshot(initial))
            if (terminal) clients.created.single().emit(packs)
            val oldTask = configure(original)
            assertEquals(0, oldTask.resumes)
            failing = true
            assertSame(
                expected,
                assertFailsWith<IllegalStateException> {
                    if (terminal) terminalStatus(events, original)
                    else
                        plugin.onDisconnect(
                            DisconnectEvent(original, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN)
                        )
                },
            )
            assertEquals(1, oldTask.resumes)
            if (!terminal) {
                assertTrue(deadline.entries.single().cancelled)
                clients.created.single().emit(packs)
                assertTrue(sentTo.isEmpty(), "late snapshot sent a pack to a disconnected player")
            }
            val newTask = configure(replacement)
            terminalStatus(events, original)
            plugin.onDisconnect(
                DisconnectEvent(original, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN)
            )
            assertEquals(0, newTask.resumes)
            terminalStatus(events, replacement)
            assertEquals(1, newTask.resumes)
            assertEquals(1, oldTask.resumes)
        } finally {
            plugin.onShutdown(ProxyShutdownEvent())
        }
    }

    private fun terminalStatus(events: FakeEventRegistry, player: Player) {
        packStatus(events, player, PlayerResourcePackStatusEvent.Status.SUCCESSFUL)
    }

    private fun packStatus(
        events: FakeEventRegistry,
        player: Player,
        status: PlayerResourcePackStatusEvent.Status,
        packId: UUID = resolvedPack().uuid,
    ) {
        (events.registered.single().second as ResourcePackStatusListener).onStatus(
            PlayerResourcePackStatusEvent(player, packId, status, null)
        )
    }

    @Test
    fun `disable during initial download preserves terminal status and unchanged switch dedupe`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        var sends = 0
        val plugin =
            plugin(gateway, clients, sender = PackSender { _, _ -> sends++ }, events = events)
        plugin.onInitialize(ProxyInitializeEvent())
        clients.created.single().emit(readyState(initial, snapshot(initial)))
        val continuation = RecordingContinuation()
        requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
            .execute(continuation)
        gateway.emit(initial.copy(enabled = false))
        terminalStatus(events, online)
        assertEquals(1, continuation.resumes)
        gateway.emit(initial)
        plugin.onServerPostConnect(ServerPostConnectEvent(online, previousServer()))
        assertEquals(1, sends)
    }

    @Test
    fun `predecessor continuation nested configuration owns latest waiter delivery and deadline`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val deadline = FakeSnapshotDeadline()
        val first = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val outer = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val latest = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val sent = mutableListOf<Player>()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                sender = PackSender { player, _ -> sent += player },
                events = events,
                deadline = deadline,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val latestContinuation = RecordingContinuation()
        requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(first, null)))
            .execute(
                object : Continuation {
                    override fun resume() {
                        requireNotNull(
                                plugin.onPlayerConfiguration(PlayerConfigurationEvent(latest, null))
                            )
                            .execute(latestContinuation)
                    }

                    override fun resumeWithException(exception: Throwable) {
                        throw exception
                    }
                }
            )
        val outerContinuation = RecordingContinuation()
        plugin
            .onPlayerConfiguration(PlayerConfigurationEvent(outer, null))
            ?.execute(outerContinuation)
        clients.created.single().emit(readyState(initial, snapshot(initial)))
        assertEquals(listOf(latest), sent)
        assertEquals(0, latestContinuation.resumes)
        deadline.entries.indices.forEach { deadline.invoke(it) }
        assertEquals(0, latestContinuation.resumes)
        terminalStatus(events, latest)
        assertEquals(1, latestContinuation.resumes)
        assertTrue(deadline.entries.all { it.cancelled })
    }

    @Test
    fun `shutdown between stopped guard and registration does not suspend configuration`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val deadline = FakeSnapshotDeadline()
        val sent = mutableListOf<Player>()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                sender = PackSender { player, _ -> sent += player },
                deadline = deadline,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val lateCallback = clients.created.single().captureListener()
        var shutdown = false
        val online =
            player(
                "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa",
                identified = {
                    if (!shutdown) {
                        shutdown = true
                        plugin.onShutdown(ProxyShutdownEvent())
                    }
                },
            )
        assertNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
        assertTrue(shutdown)
        assertEquals(emptyList(), deadline.entries)
        lateCallback(readyState(initial, snapshot(initial)))
        assertEquals(emptyList(), sent)
    }

    @Test
    fun `failed delayed send closes the connection and releases the admission`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val deadline = FakeSnapshotDeadline()
        var kicks = 0
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa") { kicks++ }
        val retried = resolvedPack(uuid = UUID.fromString("22222222-2222-2222-2222-222222222222"))
        var attempts = 0
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                sender =
                    PackSender { _, _ -> if (++attempts == 1) error("first delayed send failed") },
                events = events,
                deadline = deadline,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val continuation = RecordingContinuation()
        requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null)))
            .execute(continuation)
        val client = clients.created.single()
        client.emit(readyState(initial, snapshot(initial)))
        assertEquals(1, attempts)
        assertTrue(deadline.entries.single().cancelled)
        assertEquals(1, kicks)
        assertEquals(1, continuation.resumes)
        client.emit(readyState(initial, snapshot(initial, sequence = 2, packs = listOf(retried))))
        assertEquals(1, attempts)
        val replacement = player(online.uniqueId.toString())
        val successor = RecordingContinuation()
        requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null)))
            .execute(successor)
        terminalStatus(events, online)
        assertEquals(2, attempts)
        assertEquals(0, successor.resumes)
        (events.registered.single().second as ResourcePackStatusListener).onStatus(
            PlayerResourcePackStatusEvent(
                replacement,
                retried.uuid,
                PlayerResourcePackStatusEvent.Status.SUCCESSFUL,
                null,
            )
        )
        assertEquals(1, successor.resumes)
    }

    @Test
    fun `distinct replacement receives unchanged initial pack after predecessor success`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val first = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val replacement = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val sent = mutableListOf<Player>()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                sender = PackSender { player, _ -> sent += player },
                events = events,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        clients.created.single().emit(readyState(initial, snapshot(initial)))
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(first, null))
        terminalStatus(events, first)
        val continuation = RecordingContinuation()
        requireNotNull(plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null)))
            .execute(continuation)
        assertEquals(listOf(first, replacement), sent)
        assertEquals(0, continuation.resumes)
        terminalStatus(events, first)
        assertEquals(0, continuation.resumes)
        terminalStatus(events, replacement)
        assertEquals(1, continuation.resumes)
    }

    @Test
    fun `stale backend event cannot borrow replacement fingerprint ownership`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val first = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val replacement = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val sent = mutableListOf<Player>()
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                sender = PackSender { player, _ -> sent += player },
                events = events,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        val client = clients.created.single()
        client.emit(readyState(initial, snapshot(initial)))
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(first, null))
        terminalStatus(events, first)
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null))
        terminalStatus(events, replacement)
        sent.clear()
        client.emit(readyState(initial, snapshot(initial, sequence = 2)))
        plugin.onServerPostConnect(ServerPostConnectEvent(first, previousServer()))
        assertEquals(emptyList(), sent)
        plugin.onServerPostConnect(ServerPostConnectEvent(replacement, previousServer()))
        assertEquals(listOf(replacement), sent)
    }

    private fun previousServer() =
        Proxy.newProxyInstance(
            com.velocitypowered.api.proxy.server.RegisteredServer::class.java.classLoader,
            arrayOf(com.velocitypowered.api.proxy.server.RegisteredServer::class.java),
        ) { _, method, _ ->
            defaultValue(method.returnType)
        } as com.velocitypowered.api.proxy.server.RegisteredServer

    private class RecordingContinuation : Continuation {
        var resumes = 0

        override fun resume() {
            resumes++
        }

        override fun resumeWithException(exception: Throwable) {
            throw exception
        }
    }

    @Test
    fun `reentrant reconnect during disconnect cannot clear the new HUD session`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val old = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        val replacement = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        lateinit var instance: GroundsResourcePacksPlugin
        var query: gg.grounds.proxy.api.PlayerHudAppearanceQuery? = null
        var reconnect = false
        val registry =
            object : PlayerHudAppearanceRegistry {
                override fun register(value: gg.grounds.proxy.api.PlayerHudAppearanceQuery) {
                    query = value
                }

                override fun unregister() {
                    query = null
                }
            }
        val bridge =
            object : PlayerChatStyleBridge by NoopPlayerChatStyleBridge {
                override fun send(player: Player, snapshot: PlayerChatStyleSnapshot) {
                    if (reconnect && player === old && !snapshot.ready) {
                        reconnect = false
                        instance.onPlayerConfiguration(PlayerConfigurationEvent(replacement, null))
                        terminalStatus(events, replacement)
                    }
                }
            }
        instance =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                events = events,
                environment =
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "HUD_FONT_PACK_SHA1S" to "1".repeat(40),
                    ),
                platformLookup = ChatPlatformLookup { false },
                sidebarProtocol = { 777 },
                hudRegistry = registry,
                appliedHashes = { setOf("1".repeat(40)) },
                chatStyleBridge = bridge,
            )
        instance.onInitialize(ProxyInitializeEvent())
        clients.created
            .single()
            .emit(
                readyState(
                    initial,
                    snapshot(initial, packs = listOf(resolvedPack(role = "platform"))),
                )
            )
        instance.onPlayerConfiguration(PlayerConfigurationEvent(old, null))
        terminalStatus(events, old)
        assertTrue(query!!.appearanceOf(old.uniqueId).ready)
        reconnect = true
        instance.onDisconnect(DisconnectEvent(old, DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN))
        assertTrue(query!!.appearanceOf(replacement.uniqueId).ready)
        instance.onShutdown(ProxyShutdownEvent())
    }

    @Test
    fun `badges require a separately allowlisted loaded pack for a known Java client`() {
        val initial = settings()
        val gateway = FakeConfigGateway(ConfigRegistrationResult.ready(), initial)
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val bridge = RecordingPlayerChatStyleBridge()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        lateinit var badgeQuery: PlayerSystemBadgeQuery
        var bedrock: Boolean? = false
        val plugin =
            plugin(
                gateway,
                clients,
                events = events,
                environment =
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "CHAT_FONT_PACK_SHA1S" to "2".repeat(40),
                        "SYSTEM_BADGE_PACK_SHA1S" to "1".repeat(40),
                    ),
                appearanceProtocol = { ProtocolVersion.MINECRAFT_1_21_9 },
                platformLookup = ChatPlatformLookup { bedrock },
                systemBadgeStyleBridge = bridge,
                registerSystemBadges = { badgeQuery = it },
            )
        plugin.onInitialize(ProxyInitializeEvent())
        clients.created
            .single()
            .emit(
                readyState(
                    initial,
                    snapshot(initial, packs = listOf(resolvedPack(role = "platform"))),
                )
            )
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        assertFalse(badgeQuery.systemBadgesReady(online.uniqueId))

        terminalStatus(events, online)
        assertTrue(badgeQuery.systemBadgesReady(online.uniqueId))
        assertEquals(true, bridge.snapshots.last().second.ready)

        bedrock = null
        assertFalse(badgeQuery.systemBadgesReady(online.uniqueId))
        bedrock = true
        assertFalse(badgeQuery.systemBadgesReady(online.uniqueId))
        plugin.onServerPostConnect(ServerPostConnectEvent(online, null))
        assertEquals(false, bridge.snapshots.last().second.ready)
    }

    @Test
    fun `confirmed badge readiness reaches the pending backend before configuration finishes`() {
        val initial = settings()
        val clients = FakeClientFactory()
        val events = FakeEventRegistry()
        val online = player("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")
        var bedrock: Boolean? = false
        val sent = mutableListOf<Pair<Int, ByteArray>>()
        fun connection(index: Int) =
            java.lang.reflect.Proxy.newProxyInstance(
                com.velocitypowered.api.proxy.ServerConnection::class.java.classLoader,
                arrayOf(com.velocitypowered.api.proxy.ServerConnection::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "sendPluginMessage" -> {
                        sent += index to (args!![1] as ByteArray)
                        true
                    }
                    else -> defaultValue(method.returnType)
                }
            } as com.velocitypowered.api.proxy.ServerConnection
        val old = connection(1)
        val target = connection(2)
        val bridge =
            VelocityPlayerChatStyleBridge({}, {}, { old }, channelId = "grounds:system_badges")
        val plugin =
            plugin(
                FakeConfigGateway(ConfigRegistrationResult.ready(), initial),
                clients,
                events = events,
                environment =
                    mapOf(
                        "GROUNDS_ENVIRONMENT" to "stage",
                        "SYSTEM_BADGE_PACK_SHA1S" to "1".repeat(40),
                    ),
                appearanceProtocol = { ProtocolVersion.MINECRAFT_1_21_9 },
                platformLookup = ChatPlatformLookup { bedrock },
                systemBadgeStyleBridge = bridge,
            )
        plugin.onInitialize(ProxyInitializeEvent())
        clients.created
            .single()
            .emit(
                readyState(
                    initial,
                    snapshot(initial, packs = listOf(resolvedPack(role = "platform"))),
                )
            )
        plugin.onPlayerConfiguration(PlayerConfigurationEvent(online, null))
        terminalStatus(events, online)
        sent.clear()

        fireSubscribed(
            plugin,
            com.velocitypowered.api.event.player.configuration.PlayerFinishConfigurationEvent(
                online,
                target,
            ),
        )

        assertEquals(listOf(2), sent.map { it.first })
        assertEquals(1, sent.single().second.last().toInt())
        sent.clear()
        bedrock = true
        fireSubscribed(
            plugin,
            com.velocitypowered.api.event.player.configuration.PlayerFinishConfigurationEvent(
                online,
                target,
            ),
        )
        assertEquals(listOf(2), sent.map { it.first })
        assertEquals(0, sent.single().second.last().toInt())
        plugin.onShutdown(ProxyShutdownEvent())
        sent.clear()
        fireSubscribed(
            plugin,
            com.velocitypowered.api.event.player.configuration.PlayerFinishConfigurationEvent(
                online,
                target,
            ),
        )
        assertTrue(sent.isEmpty())
    }

    private fun plugin(
        gateway: ResourcePackConfigGateway,
        clients: FakeClientFactory,
        directory: Path = Files.createTempDirectory("resourcepacks-plugin-test"),
        online: Collection<com.velocitypowered.api.proxy.Player> = emptyList(),
        sender: PackSender = PackSender { _, _ -> },
        events: FakeEventRegistry = FakeEventRegistry(),
        log: FakeResourcePackLog = FakeResourcePackLog(),
        deadline: ResourcePackSnapshotDeadline = FakeSnapshotDeadline(),
        environment: Map<String, String> = mapOf("GROUNDS_ENVIRONMENT" to "stage"),
        appearanceProtocol: (UUID) -> ProtocolVersion? = { null },
        platformLookup: ChatPlatformLookup = ChatPlatformLookup { null },
        appearanceRegistry: PlayerChatAppearanceRegistry = NoopPlayerChatAppearanceRegistry,
        chatStyleBridge: PlayerChatStyleBridge = NoopPlayerChatStyleBridge,
        sidebarStyleBridge: PlayerChatStyleBridge = NoopPlayerChatStyleBridge,
        dialogueStyleBridge: PlayerChatStyleBridge = NoopPlayerChatStyleBridge,
        systemBadgeStyleBridge: PlayerChatStyleBridge = NoopPlayerChatStyleBridge,
        registerSystemBadges: (PlayerSystemBadgeQuery) -> Unit = {},
        sidebarProtocol: (UUID) -> Int? = { appearanceProtocol(it)?.protocol },
        hudRegistry: PlayerHudAppearanceRegistry = NoopPlayerHudAppearanceRegistry,
        appliedHashes: (UUID) -> Set<String> = { emptySet() },
        downloadDeadline: ResourcePackAdmissionDeadline = FakeAdmissionDeadline(),
        maxActivePacks: Int = 4096,
        maxWaitingForSnapshot: Int = 4096,
        maxDisplacedDisconnects: Int = 4096,
    ) =
        GroundsResourcePacksPlugin(
            dataDirectory = directory,
            environment = { environment },
            configGateway = gateway,
            clientFactory = clients,
            sender = sender,
            eventRegistry = events,
            log = log,
            snapshotDeadline = deadline,
            appearanceProtocol = appearanceProtocol,
            platformLookup = platformLookup,
            appearanceRegistry = appearanceRegistry,
            chatStyleBridge = chatStyleBridge,
            sidebarStyleBridge = sidebarStyleBridge,
            dialogueStyleBridge = dialogueStyleBridge,
            systemBadgeStyleBridge = systemBadgeStyleBridge,
            registerSystemBadges = registerSystemBadges,
            sidebarProtocol = sidebarProtocol,
            hudRegistry = hudRegistry,
            appliedHashes = appliedHashes,
            downloadDeadline = downloadDeadline,
            maxActivePacks = maxActivePacks,
            maxWaitingForSnapshot = maxWaitingForSnapshot,
            maxDisplacedDisconnects = maxDisplacedDisconnects,
        )

    private fun fireSubscribed(plugin: GroundsResourcePacksPlugin, event: Any) {
        GroundsResourcePacksPlugin::class
            .java
            .declaredMethods
            .filter { method ->
                method.getAnnotation(Subscribe::class.java) != null &&
                    method.parameterTypes.contentEquals(arrayOf(event.javaClass))
            }
            .forEach { method -> method.invoke(plugin, event) }
    }
}

internal class RecordingPlayerChatStyleBridge(
    var connected: Boolean = true,
    channel: String = PlayerChatStylePayload.CHANNEL,
) : PlayerChatStyleBridge {
    override val identifier =
        com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier.from(channel)
    val snapshots = mutableListOf<Pair<UUID, PlayerChatStyleSnapshot>>()
    var registrations = 0
    var unregistrations = 0

    override fun register() {
        registrations++
    }

    override fun unregister() {
        unregistrations++
    }

    override fun send(player: Player, snapshot: PlayerChatStyleSnapshot) {
        if (connected) snapshots += player.uniqueId to snapshot
    }

    override fun sendTo(
        server: com.velocitypowered.api.proxy.ServerConnection,
        player: Player,
        snapshot: PlayerChatStyleSnapshot,
    ) {
        send(player, snapshot)
    }
}

internal class RecordingPlayerChatAppearanceRegistry : PlayerChatAppearanceRegistry {
    var query: PlayerChatAppearanceQuery? = null
    var unregisters = 0

    override fun register(query: PlayerChatAppearanceQuery) {
        this.query = query
    }

    override fun unregister() {
        unregisters++
        query = null
    }
}

internal class FakeSnapshotDeadline : ResourcePackSnapshotDeadline {
    data class Entry(val action: () -> Unit, var cancelled: Boolean = false)

    val entries = mutableListOf<Entry>()
    var onSchedule: (() -> Unit)? = null
    var throwOnSchedule = false

    override fun schedule(action: () -> Unit): AutoCloseable {
        if (throwOnSchedule) error("schedule failed")
        val entry = Entry(action)
        entries += entry
        onSchedule?.invoke()
        return AutoCloseable { entry.cancelled = true }
    }

    fun invoke(index: Int = 0) = entries[index].action()

    override fun close() {
        entries.forEach { it.cancelled = true }
    }
}

private class FakeAdmissionDeadline : ResourcePackAdmissionDeadline {
    data class Entry(val at: Long, val action: () -> Unit, var cancelled: Boolean = false)

    val entries = mutableListOf<Entry>()
    private var time = 0L

    override fun schedule(delaySeconds: Long, action: () -> Unit): AutoCloseable {
        val entry = Entry(time + delaySeconds, action)
        entries += entry
        return AutoCloseable { entry.cancelled = true }
    }

    fun advanceBy(seconds: Long) {
        time += seconds
        entries
            .toList()
            .filter { it.at <= time && !it.cancelled }
            .forEach {
                it.cancelled = true
                it.action()
            }
    }

    override fun close() {
        entries.forEach { it.cancelled = true }
    }
}

internal class FakeResourcePackConfigBackend(
    initial: ResourcePackSettings?,
    private val registrationResult: ConfigRegistrationResult = ConfigRegistrationResult.ready(),
) : ResourcePackConfigBackend {
    @Volatile private var current = initial
    private var listener: (() -> Unit)? = null
    private val pauseCurrentRead = AtomicBoolean(false)
    private var duringSubscription: ResourcePackSettings? = null
    private var beforeListenerInstallation: ResourcePackSettings? = null
    private var currentReadFailure: RuntimeException? = null
    var currentReads = 0
        private set

    val currentReadEntered = CountDownLatch(1)
    val releaseCurrentRead = CountDownLatch(1)

    override fun register(
        definition: ConfigDefinition<ResourcePackSettings>,
        app: String,
        environment: String,
        mode: ConfigStartupMode,
    ): ConfigRegistrationResult = registrationResult

    override fun current(definition: ConfigDefinition<ResourcePackSettings>): ResourcePackSettings {
        currentReads += 1
        currentReadFailure?.let { throw it }
        val captured = current
        if (pauseCurrentRead.compareAndSet(true, false)) {
            currentReadEntered.countDown()
            releaseCurrentRead.await(1, TimeUnit.SECONDS)
        }
        return captured ?: throw ConfigDefinitionNotReadyException(definition)
    }

    override fun onChange(
        definition: ConfigDefinition<ResourcePackSettings>,
        listener: () -> Unit,
    ) {
        beforeListenerInstallation?.let { current = it }
        this.listener = listener
        duringSubscription?.let {
            current = it
            listener()
        }
    }

    fun pauseNextCurrentRead() {
        pauseCurrentRead.set(true)
    }

    fun publishDuringSubscription(settings: ResourcePackSettings) {
        duringSubscription = settings
    }

    fun becomeAvailableBeforeListenerInstallation(settings: ResourcePackSettings) {
        beforeListenerInstallation = settings
    }

    fun failCurrentRead(failure: RuntimeException) {
        currentReadFailure = failure
    }

    fun captureChange(settings: ResourcePackSettings): () -> Unit {
        current = settings
        return checkNotNull(listener)
    }

    fun publishChange(settings: ResourcePackSettings) {
        current = settings
        checkNotNull(listener).invoke()
    }
}

internal data class Registration(
    val app: String,
    val environment: String,
    val mode: ConfigStartupMode,
)

internal class FakeConfigGateway(
    private val result: ConfigRegistrationResult,
    private var current: ResourcePackSettings? = null,
) : ResourcePackConfigGateway {
    var registration: Registration? = null
    var registrations = 0
    var registeredDefinition: ConfigDefinition<ResourcePackSettings>? = null
    var observedDefinition: ConfigDefinition<ResourcePackSettings>? = null
    var currentReads = 0
    var subscribed = false
    var listenerClosed = false
    private var listener: ((ResourcePackSettings) -> Unit)? = null

    override fun register(
        definition: ConfigDefinition<ResourcePackSettings>,
        app: String,
        environment: String,
        mode: ConfigStartupMode,
    ): ConfigRegistrationResult {
        registrations += 1
        registeredDefinition = definition
        registration = Registration(app, environment, mode)
        return result
    }

    private fun current(): ResourcePackSettings {
        currentReads += 1
        return checkNotNull(current)
    }

    override fun onChange(
        definition: ConfigDefinition<ResourcePackSettings>,
        listener: (ResourcePackSettings) -> Unit,
    ): ResourcePackConfigSubscription {
        observedDefinition = definition
        subscribed = true
        this.listener = listener
        return object : ResourcePackConfigSubscription {
            override fun deliverLatestIfAvailable() {
                currentReads += 1
                current?.let(listener)
            }

            override fun close() {
                listenerClosed = true
                this@FakeConfigGateway.listener = null
            }
        }
    }

    fun emit(settings: ResourcePackSettings) {
        current = settings
        listener?.invoke(settings)
    }
}

internal class FakeClientFactory : ResourcePackClientFactory {
    val created = mutableListOf<FakeResourcePackClient>()
    val cacheDirectories = mutableListOf<Path>()

    override fun create(source: PackSetSource, cacheDirectory: Path): ResourcePackClient {
        cacheDirectories.add(cacheDirectory)
        return FakeResourcePackClient(source).also(created::add)
    }
}

internal class FakeResourcePackClient(source: PackSetSource) : ResourcePackClient {
    private var currentState =
        PackSetClientState(source, null, null, PackSetClientStatus.STARTING, null)
    private var listener: ((PackSetClientState) -> Unit)? = null
    var starts = 0
    val reconfigurations = mutableListOf<PackSetSource>()
    var listenerClosed = false
    var closed = false

    override fun state(): PackSetClientState = currentState

    override fun start() {
        starts += 1
    }

    override fun reconfigure(source: PackSetSource) {
        reconfigurations += source
    }

    override fun addListener(listener: (PackSetClientState) -> Unit): AutoCloseable {
        this.listener = listener
        return AutoCloseable {
            listenerClosed = true
            this.listener = null
        }
    }

    override fun close() {
        closed = true
        currentState =
            currentState.copy(
                current = null,
                degradedFallback = null,
                status = PackSetClientStatus.CLOSED,
            )
    }

    fun emit(state: PackSetClientState) {
        currentState = state
        listener?.invoke(state)
    }

    fun captureListener(): (PackSetClientState) -> Unit = requireNotNull(listener)
}

internal class FakeEventRegistry : ResourcePackEventRegistry {
    val registered = mutableListOf<Pair<Any, Any>>()
    val unregistered = mutableListOf<Pair<Any, Any>>()

    override fun register(owner: Any, listener: Any) {
        registered += owner to listener
    }

    override fun unregister(owner: Any, listener: Any) {
        unregistered += owner to listener
    }
}

internal class FakeResourcePackLog : ResourcePackLog {
    val messages = mutableListOf<String>()

    override fun info(message: String) {
        messages += message
    }

    override fun warn(message: String) {
        messages += message
    }
}
