package com.streamhub.tv.shell

import com.streamhub.tv.core.data.repo.PlaybackCoordinator
import com.streamhub.tv.core.player.PlayerFactory
import com.streamhub.tv.core.player.startPositionOf

/**
 * Just before the player screen is started for [key]: the resolved title starts loading, from where
 * the player will start it, on the engine the player takes (PlayerFactory.preload), so the stream and
 * the decoders get going while the activity opens. Only for a press of Play (a room's seat is put by
 * RoomRepository without a request and starts where the room is, so it is left to the player).
 * False when nothing was preloaded. Main thread.
 */
fun preloadPlayer(coordinator: PlaybackCoordinator, factory: PlayerFactory, key: String): Boolean {
    if (coordinator.requestFor(key) == null) return false
    val d = coordinator.take(key) ?: return false
    return factory.preload(d, startPositionOf(d))
}
