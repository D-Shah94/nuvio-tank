package com.nuvio.tank

data class RemotePlayerState(
    val active: Boolean = false,
    val title: String = "",
    val isPlaying: Boolean = false,
    val isLiveTv: Boolean = false,
    val volumePercent: Int = 100,
    val positionText: String = "",
    val canZapChannels: Boolean = false
)

object PlayerRemoteBus {

    interface PlayerController {
        fun onRemotePlayPause()
        fun onRemoteSeekDelta(deltaMs: Long)
        fun onRemoteSetVolume(percent: Int)
        fun onRemoteToggleMute()
        fun onRemoteZapChannel(delta: Int)
        fun getRemoteState(): RemotePlayerState
    }

    @Volatile
    private var activePlayer: PlayerController? = null

    @Volatile
    var onRemoteSearch: ((mode: String, query: String) -> Unit)? = null

    fun registerPlayer(controller: PlayerController) {
        activePlayer = controller
    }

    fun unregisterPlayer(controller: PlayerController) {
        if (activePlayer === controller) {
            activePlayer = null
        }
    }

    fun getPlayerState(fallbackVolume: Int): RemotePlayerState {
        return activePlayer?.getRemoteState() ?: RemotePlayerState(
            active = false,
            volumePercent = fallbackVolume
        )
    }

    fun playPause(): Boolean {
        val p = activePlayer ?: return false
        p.onRemotePlayPause()
        return true
    }

    fun seekDelta(deltaMs: Long): Boolean {
        val p = activePlayer ?: return false
        p.onRemoteSeekDelta(deltaMs)
        return true
    }

    fun setVolume(percent: Int): Boolean {
        val p = activePlayer ?: return false
        p.onRemoteSetVolume(percent)
        return true
    }

    fun toggleMute(): Boolean {
        val p = activePlayer ?: return false
        p.onRemoteToggleMute()
        return true
    }

    fun zapChannel(delta: Int): Boolean {
        val p = activePlayer ?: return false
        p.onRemoteZapChannel(delta)
        return true
    }

    fun triggerSearch(mode: String, query: String): Boolean {
        val cb = onRemoteSearch ?: return false
        cb(mode, query)
        return true
    }
}
