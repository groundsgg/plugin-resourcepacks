package gg.grounds.resourcepacks.velocity

import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent.Status
import com.velocitypowered.api.proxy.Player
import gg.grounds.resourcepacks.client.PackSetClientState
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import net.kyori.adventure.text.Component

fun interface PackSender {
    fun send(player: Player, request: net.kyori.adventure.resource.ResourcePackRequest)
}

internal enum class InitialPackDelivery {
    SENT,
    WAITING_FOR_SNAPSHOT,
    EXISTING_SESSION,
    REJECTED,
    SEND_FAILED,
    NO_REQUEST,
}

internal class InitialDeliverySession
internal constructor(val player: Player, val configuration: CompletableFuture<Void>? = null) {
    @Volatile var disconnectQueued: CompletableFuture<Void>? = null
    val disconnectStarted = AtomicBoolean(false)
    val disconnectRetryAvailable = AtomicBoolean(false)
    val disconnectWaiterAttached = AtomicBoolean(false)
    var disconnectReason: Component? = null

    fun completeDisconnect() {
        disconnectQueued?.let { queued ->
            queued.complete(null)
            configuration?.complete(null)
        }
    }
}

internal fun interface ResourcePackDeliveryObserver {
    fun sent(player: Player, prepared: PreparedPackRequest)
}

internal fun interface ResourcePackDeliveryExpectation {
    fun expect(player: Player, prepared: PreparedPackRequest): () -> Unit
}

internal fun interface InitialPackDeliveryCompletion {
    fun completed(playerId: UUID, session: InitialDeliverySession, delivery: InitialPackDelivery)
}

internal enum class PackDeliveryFailure {
    CAPACITY,
    OVERLAP,
    TIMEOUT,
    SCHEDULER_UNAVAILABLE,
}

internal data class OwnedPackStatus(
    val session: InitialDeliverySession,
    val targetId: String?,
    val initial: Boolean = false,
    val required: Boolean = false,
)

internal class ResourcePackCoordinator(
    private val settings: () -> ResourcePackSettings?,
    private val clientState: () -> PackSetClientState,
    private val sender: PackSender,
    private val requestFactory: VelocityPackRequestFactory,
    private val deliveryObserver: ResourcePackDeliveryObserver =
        ResourcePackDeliveryObserver { _, _ ->
        },
    private val deliveryExpectation: ResourcePackDeliveryExpectation =
        ResourcePackDeliveryExpectation { _, _ ->
            {}
        },
    private val initialDeliveryCompleted: InitialPackDeliveryCompletion =
        InitialPackDeliveryCompletion { _, _, _ ->
        },
    private val deadline: ResourcePackAdmissionDeadline = ScheduledResourcePackAdmissionDeadline(),
    private val deliveryFailed:
        (InitialDeliverySession, Boolean, Boolean, PackDeliveryFailure) -> Unit =
        { _, _, _, _ ->
        },
    private val maxActivePacks: Int = 4096,
    private val maxWaitingForSnapshot: Int = 4096,
) {
    private val delivery = Any()
    private val latestOffer = HashMap<UUID, LatestOffer>()
    private val pendingInitial = HashMap<UUID, InitialDeliverySession>()
    private val initiallyCompleted = HashMap<UUID, InitialDeliverySession>()
    private val dispatching = HashMap<UUID, PackDispatch>()
    private val targetAttributions = LinkedHashMap<PlayerPack, TargetAttribution>(16, 0.75f, true)
    private val activePacks = HashMap<UUID, MutableMap<UUID, PackDispatch>>()
    private val quarantined = HashMap<UUID, MutableSet<UUID>>()
    private var reservedPackCount = 0
    private var closed = false

    fun newInitialSession(player: Player, configuration: CompletableFuture<Void>? = null) =
        InitialDeliverySession(player, configuration)

    fun onLogin(player: Player): InitialPackDelivery = onLogin(player, newInitialSession(player))

    fun onLogin(
        player: Player,
        session: InitialDeliverySession,
        register: () -> Boolean = { true },
    ): InitialPackDelivery {
        val staged =
            synchronized(delivery) {
                if (closed || session.player !== player) return InitialPackDelivery.NO_REQUEST
                val playerId = player.uniqueId
                val previous = sessionFor(playerId)
                val samePlayer = previous?.takeIf { it.player === player }
                if (samePlayer?.disconnectQueued != null)
                    return InitialPackDelivery.EXISTING_SESSION
                val configured = settings()
                val prepared =
                    configured
                        ?.takeIf { it.enabled }
                        ?.let { requestFactory.prepare(it, clientState()) }
                if (samePlayer != null) {
                    if (pendingInitial[playerId] === samePlayer)
                        return InitialPackDelivery.EXISTING_SESSION
                    val inFlight =
                        dispatching[playerId] ?: activePacks[playerId]?.values?.lastOrNull()
                    if (inFlight != null || samePlayer.configuration?.isDone == false) {
                        val required = configured?.enabled != false && configured?.required != false
                        val fingerprint = prepared?.fingerprint
                        val awaitingSameOffer =
                            inFlight?.initial == true &&
                                inFlight.prepared.fingerprint == fingerprint
                        val confirmed =
                            latestOffer[playerId]?.let {
                                it.confirmed && it.fingerprint == fingerprint
                            } == true
                        if (!required || awaitingSameOffer || confirmed)
                            return InitialPackDelivery.EXISTING_SESSION
                        closeSessionLocked(playerId, samePlayer)
                        return@synchronized StagedDelivery(
                            InitialPackDelivery.EXISTING_SESSION,
                            rejectedSession = samePlayer,
                        )
                    }
                }
                if (!register()) return InitialPackDelivery.NO_REQUEST
                if (previous != null && samePlayer == null) forgetLocked(playerId)
                initiallyCompleted.remove(playerId)
                when {
                    prepared != null -> {
                        initiallyCompleted[playerId] = session
                        stageLocked(
                            playerId,
                            session,
                            prepared,
                            configured.downloadTimeoutSeconds,
                            initial = true,
                        )
                    }
                    configured?.enabled == false -> StagedDelivery(InitialPackDelivery.NO_REQUEST)
                    pendingInitial.size >= maxWaitingForSnapshot ->
                        StagedDelivery(
                            InitialPackDelivery.REJECTED,
                            failure = PackDeliveryFailure.CAPACITY,
                        )
                    else -> {
                        pendingInitial[playerId] = session
                        StagedDelivery(InitialPackDelivery.WAITING_FOR_SNAPSHOT)
                    }
                }.also { if (it.attempt == null) finishInitialLocked(playerId, session, it.result) }
            }
        return finishStaged(session, staged, initial = true, isolateSendFailure = false)
    }

    fun onServerSwitch(player: Player) =
        onServerSwitch(player, synchronized(delivery) { initiallyCompleted[player.uniqueId] })

    fun onServerSwitch(player: Player, session: InitialDeliverySession?) {
        session ?: return
        val staged =
            synchronized(delivery) {
                val playerId = player.uniqueId
                if (
                    closed ||
                        session.player !== player ||
                        initiallyCompleted[playerId] !== session ||
                        session.disconnectQueued != null
                )
                    return
                val configured = settings() ?: return
                val prepared = requestFactory.prepare(configured, clientState()) ?: return
                stageLocked(
                    playerId,
                    session,
                    prepared,
                    configured.downloadTimeoutSeconds,
                    initial = false,
                )
            }
        finishStaged(session, staged, initial = false, isolateSendFailure = true)
    }

    fun onSnapshot(state: PackSetClientState) {
        val sessions = synchronized(delivery) { pendingInitial.values.toList() }
        sessions.forEach { session ->
            val playerId = session.player.uniqueId
            val staged =
                synchronized(delivery) {
                    if (
                        closed ||
                            pendingInitial[playerId] !== session ||
                            dispatching.containsKey(playerId)
                    )
                        return@forEach
                    val configured = settings() ?: return@forEach
                    if (!configured.enabled) StagedDelivery(InitialPackDelivery.NO_REQUEST)
                        else {
                            val prepared =
                                requestFactory.prepare(configured, state) ?: return@forEach
                            stageLocked(
                                playerId,
                                session,
                                prepared,
                                configured.downloadTimeoutSeconds,
                                initial = true,
                            )
                        }
                        .also {
                            if (it.attempt == null)
                                finishInitialLocked(playerId, session, it.result)
                        }
                }
            val result =
                try {
                    finishStaged(session, staged, initial = true, isolateSendFailure = true)
                } catch (failure: Throwable) {
                    initialDeliveryCompleted.completed(
                        playerId,
                        session,
                        InitialPackDelivery.SEND_FAILED,
                    )
                    throw failure
                }
            if (result != InitialPackDelivery.WAITING_FOR_SNAPSHOT)
                initialDeliveryCompleted.completed(playerId, session, result)
        }
    }

    fun onSettingsChanged(@Suppress("UNUSED_PARAMETER") settings: ResourcePackSettings) =
        reconcileSettings {
            true
        }

    fun reconcileSettings(mutation: () -> Boolean) {
        if (synchronized(delivery) { !closed } && mutation()) onSnapshot(clientState())
    }

    fun forget(playerId: UUID) = synchronized(delivery) { forgetLocked(playerId) }

    fun forget(playerId: UUID, session: InitialDeliverySession) =
        synchronized(delivery) { if (sessionFor(playerId) === session) forgetLocked(playerId) }

    fun cancelInitial(playerId: UUID, session: InitialDeliverySession): Boolean =
        synchronized(delivery) {
            if (pendingInitial[playerId] !== session) return@synchronized false
            closeSessionLocked(playerId, session)
            true
        }

    fun ownsSession(playerId: UUID, session: InitialDeliverySession): Boolean =
        synchronized(delivery) { sessionFor(playerId) === session }

    fun closeSession(playerId: UUID, session: InitialDeliverySession): CompletableFuture<Void>? =
        synchronized(delivery) {
            if (sessionFor(playerId) !== session) return@synchronized null
            closeSessionLocked(playerId, session)
        }

    internal fun targetId(playerId: UUID, packId: UUID?): String? =
        synchronized(delivery) {
            packId?.let { targetAttribution(PlayerPack(playerId, it)) }?.targetId
        }

    internal fun ownsPack(playerId: UUID, packId: UUID?): Boolean =
        synchronized(delivery) {
            packId != null && targetAttribution(PlayerPack(playerId, packId)) != null
        }

    internal fun ownsPack(player: Player, packId: UUID?): Boolean =
        synchronized(delivery) {
            sessionFor(player.uniqueId)?.player === player && ownsPack(player.uniqueId, packId)
        }

    internal fun observeStatus(player: Player, packId: UUID, status: Status): OwnedPackStatus? =
        synchronized(delivery) {
            val playerId = player.uniqueId
            val session =
                sessionFor(playerId)?.takeIf { it.player === player && it.disconnectQueued == null }
                    ?: return@synchronized null
            val key = PlayerPack(playerId, packId)
            val active = activePacks[playerId]?.get(packId)
            val attribution = targetAttribution(key) ?: return@synchronized null
            if (active == null) return@synchronized OwnedPackStatus(session, attribution.targetId)
            if (!status.isIntermediate) {
                if (active.initial && active.required && status != Status.SUCCESSFUL) {
                    closeSessionLocked(playerId, session)
                } else {
                    if (status != Status.SUCCESSFUL) active.allSuccessful = false
                    releasePackLocked(active, packId)
                    rememberLocked(key, attribution)
                    if (active.remaining.isEmpty()) {
                        active.offer.confirmed = active.allSuccessful
                        active.handle?.close()
                    }
                }
            }
            OwnedPackStatus(session, attribution.targetId, active.initial, active.required)
        }

    internal fun clear() {
        synchronized(delivery) {
            closed = true
            activePacks.values.flatMap { it.values }.toSet().forEach(::releaseLocked)
            pendingInitial.clear()
            initiallyCompleted.clear()
            dispatching.clear()
            latestOffer.clear()
            quarantined.clear()
            reservedPackCount = 0
            targetAttributions.clear()
        }
        deadline.close()
    }

    private fun sessionFor(playerId: UUID) =
        pendingInitial[playerId] ?: initiallyCompleted[playerId]

    private fun finishInitialLocked(
        playerId: UUID,
        session: InitialDeliverySession,
        result: InitialPackDelivery,
    ) {
        if (result == InitialPackDelivery.WAITING_FOR_SNAPSHOT) return
        pendingInitial.remove(playerId, session)
        initiallyCompleted[playerId] = session
    }

    private fun forgetLocked(playerId: UUID, preserveQuarantine: Boolean = false) {
        pendingInitial.remove(playerId)
        initiallyCompleted.remove(playerId)
        latestOffer.remove(playerId)
        dispatching.remove(playerId)
        if (!preserveQuarantine) reservedPackCount -= quarantined.remove(playerId)?.size ?: 0
        activePacks[playerId]?.values?.toSet()?.forEach(::releaseLocked)
        targetAttributions.keys.removeIf { it.playerId == playerId }
    }

    private fun closeSessionLocked(
        playerId: UUID,
        session: InitialDeliverySession,
    ): CompletableFuture<Void> {
        session.disconnectQueued?.let {
            return it
        }
        val disconnected = CompletableFuture<Void>()
        session.disconnectQueued = disconnected
        forgetLocked(playerId, preserveQuarantine = true)
        initiallyCompleted[playerId] = session
        return disconnected
    }

    private fun stageLocked(
        playerId: UUID,
        session: InitialDeliverySession,
        prepared: PreparedPackRequest,
        timeoutSeconds: Long,
        initial: Boolean,
    ): StagedDelivery {
        val latest = latestOffer[playerId]
        if (
            latest?.fingerprint == prepared.fingerprint &&
                (latest.confirmed ||
                    !initial && (latest.enqueued || dispatching.containsKey(playerId)))
        )
            return StagedDelivery(InitialPackDelivery.SENT)
        val blocked = quarantined[playerId]
        if (blocked != null && prepared.packIds.any(blocked::contains)) {
            if (initial && !prepared.request.required())
                return StagedDelivery(InitialPackDelivery.NO_REQUEST)
            return StagedDelivery(
                InitialPackDelivery.REJECTED,
                failure = PackDeliveryFailure.OVERLAP,
            )
        }
        // The client identifies a response by pack ID. Overlapping offers cannot share one ID.
        val existing = activePacks[playerId]
        if (
            dispatching.containsKey(playerId) ||
                existing != null && prepared.packIds.any(existing::containsKey)
        )
            return StagedDelivery(
                InitialPackDelivery.REJECTED,
                failure = PackDeliveryFailure.OVERLAP,
            )
        if (prepared.packIds.size > maxActivePacks - reservedPackCount)
            return StagedDelivery(
                InitialPackDelivery.REJECTED,
                failure = PackDeliveryFailure.CAPACITY,
            )
        val attributions =
            prepared.packIds.associateWith { packId ->
                val previous = targetAttributions[PlayerPack(playerId, packId)]
                TargetAttribution(
                    if (previous == null || previous.targetId == prepared.targetId)
                        prepared.targetId
                    else null
                )
            }
        val attempt =
            PackDispatch(playerId, session, prepared, initial, timeoutSeconds, attributions)
        // Cached responses can arrive during the send, so install ownership and expectations first.
        attempt.rollback = deliveryExpectation.expect(session.player, prepared)
        dispatching[playerId] = attempt
        latestOffer[playerId] = attempt.offer
        if (initial) finishInitialLocked(playerId, session, InitialPackDelivery.SENT)
        if (prepared.packIds.isNotEmpty()) {
            val packs = activePacks.getOrPut(playerId, ::HashMap)
            prepared.packIds.forEach { packs[it] = attempt }
            reservedPackCount += prepared.packIds.size
        }
        return StagedDelivery(InitialPackDelivery.SENT, attempt)
    }

    private fun finishStaged(
        session: InitialDeliverySession,
        staged: StagedDelivery,
        initial: Boolean,
        isolateSendFailure: Boolean,
    ): InitialPackDelivery {
        val attempt =
            staged.attempt
                ?: return staged.result.also {
                    if (staged.rejectedSession != null)
                        deliveryFailed(
                            staged.rejectedSession,
                            true,
                            true,
                            PackDeliveryFailure.OVERLAP,
                        )
                    else if (!initial)
                        staged.failure?.let { failure ->
                            deliveryFailed(session, false, false, failure)
                        }
                }
        val playerId = attempt.playerId
        if (synchronized(delivery) { dispatching[playerId] !== attempt })
            return InitialPackDelivery.NO_REQUEST
        try {
            sender.send(session.player, attempt.prepared.request)
        } catch (failure: Throwable) {
            synchronized(delivery) {
                if (dispatching.remove(playerId, attempt)) {
                    releaseLocked(attempt)
                    latestOffer.remove(playerId, attempt.offer)
                }
                attempt.rollback()
            }
            if (isolateSendFailure && failure is Exception) return InitialPackDelivery.SEND_FAILED
            throw failure
        }
        val delivered =
            synchronized(delivery) {
                if (!dispatching.remove(playerId, attempt)) false
                else {
                    attempt.offer.enqueued = true
                    true
                }
            }
        if (!delivered) return InitialPackDelivery.NO_REQUEST
        scheduleDeadline(attempt)
        try {
            deliveryObserver.sent(session.player, attempt.prepared)
        } catch (_: Exception) {}
        return InitialPackDelivery.SENT
    }

    private fun scheduleDeadline(attempt: PackDispatch) {
        if (synchronized(delivery) { attempt.remaining.isEmpty() }) return
        val handle =
            try {
                deadline.schedule(attempt.timeoutSeconds) {
                    expire(attempt, PackDeliveryFailure.TIMEOUT)
                }
            } catch (_: Exception) {
                expire(attempt, PackDeliveryFailure.SCHEDULER_UNAVAILABLE)
                return
            }
        synchronized(delivery) {
            if (attempt.remaining.isEmpty()) handle.close() else attempt.handle = handle
        }
    }

    private fun expire(attempt: PackDispatch, failure: PackDeliveryFailure) {
        val expired =
            synchronized(delivery) {
                if (
                    closed ||
                        sessionFor(attempt.playerId) !== attempt.session ||
                        attempt.remaining.isEmpty()
                )
                    false
                else {
                    if (attempt.required) {
                        closeSessionLocked(attempt.playerId, attempt.session)
                    } else {
                        val ambiguous = attempt.remaining.toSet()
                        ambiguous.forEach {
                            targetAttributions.remove(PlayerPack(attempt.playerId, it))
                        }
                        releaseLocked(attempt)
                        quarantined.getOrPut(attempt.playerId, ::HashSet).addAll(ambiguous)
                        reservedPackCount += ambiguous.size
                    }
                    true
                }
            }
        if (expired) deliveryFailed(attempt.session, attempt.initial, attempt.required, failure)
    }

    private fun releaseLocked(attempt: PackDispatch) {
        attempt.remaining.toList().forEach { releasePackLocked(attempt, it) }
        attempt.handle?.close()
    }

    private fun releasePackLocked(attempt: PackDispatch, packId: UUID) {
        val packs = activePacks[attempt.playerId] ?: return
        if (!packs.remove(packId, attempt)) return
        reservedPackCount--
        attempt.remaining.remove(packId)
        if (packs.isEmpty()) activePacks.remove(attempt.playerId)
    }

    private fun targetAttribution(key: PlayerPack) =
        activePacks[key.playerId]?.get(key.packId)?.attributions?.get(key.packId)
            ?: targetAttributions[key]

    private fun rememberLocked(key: PlayerPack, attribution: TargetAttribution) {
        targetAttributions[key] = attribution
        if (targetAttributions.size > MAX_STATUS_ATTRIBUTIONS) {
            val oldest = targetAttributions.entries.iterator()
            oldest.next()
            oldest.remove()
        }
    }

    private data class PlayerPack(val playerId: UUID, val packId: UUID)

    private data class TargetAttribution(val targetId: String?)

    private data class StagedDelivery(
        val result: InitialPackDelivery,
        val attempt: PackDispatch? = null,
        val failure: PackDeliveryFailure? = null,
        val rejectedSession: InitialDeliverySession? = null,
    )

    private class LatestOffer(val fingerprint: String) {
        var enqueued = false
        var confirmed = false
    }

    private class PackDispatch(
        val playerId: UUID,
        val session: InitialDeliverySession,
        val prepared: PreparedPackRequest,
        val initial: Boolean,
        val timeoutSeconds: Long,
        val attributions: Map<UUID, TargetAttribution>,
    ) {
        val required: Boolean = prepared.request.required()
        val offer = LatestOffer(prepared.fingerprint)
        var allSuccessful = true
        val remaining = attributions.keys.toMutableSet()
        var rollback: () -> Unit = {}
        var handle: AutoCloseable? = null
    }

    private companion object {
        const val MAX_STATUS_ATTRIBUTIONS = 4096
    }
}
