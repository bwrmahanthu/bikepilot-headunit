package com.andrerinas.openheadunit.bike.aa

enum class AaConnectionState {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED,
    ERROR
}

enum class AaTransport {
    NONE,
    WIRELESS,
    USB,
    SELF_MODE
}

data class AaHostState(
    val connectionState: AaConnectionState = AaConnectionState.DISCONNECTED,
    val transport: AaTransport = AaTransport.NONE,
    val statusMessage: String = "Android Auto idle",
    val mediaTitle: String = "",
    val mediaArtist: String = "",
    val mediaAlbum: String = "",
    val isPlaying: Boolean = false,
    val playbackProgressSec: Int = 0,
    val playbackDurationSec: Int = 0,
    val negotiatedWidth: Int = 1280,
    val negotiatedHeight: Int = 720
)
