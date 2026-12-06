package gg.grounds.resourcepacks.velocity

import com.velocitypowered.api.event.Subscribe
import com.velocitypowered.api.event.player.PlayerResourcePackStatusEvent
import com.velocitypowered.api.proxy.Player
import java.util.UUID

internal class ResourcePackStatusListener(
    private val metrics: ResourcePackMetrics,
    private val ownership: (Player, UUID, PlayerResourcePackStatusEvent.Status) -> OwnedPackStatus?,
    private val log: ResourcePackLog,
    private val statusObserver:
        (OwnedPackStatus, UUID, PlayerResourcePackStatusEvent.Status) -> Unit =
        { _, _, _ ->
        },
) {
    @Subscribe
    fun onStatus(event: PlayerResourcePackStatusEvent) {
        val packId = event.packId ?: return
        val owned = ownership(event.player, packId, event.status) ?: return
        statusObserver(owned, packId, event.status)
        metrics.record(event.status)
        log.info(
            "Resource-pack status (playerId=${event.player.uniqueId}, packId=$packId, " +
                "targetId=${owned.targetId ?: "unknown"}, status=${event.status})"
        )
    }
}
