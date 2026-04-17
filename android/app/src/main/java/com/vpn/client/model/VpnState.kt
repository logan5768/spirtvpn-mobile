package com.vpn.client.model

/**
 * Every procedure has a unique state identifier.
 * UI subscribes to this — one place per state for buttons/animations.
 * Designer knows exactly how many states to draw.
 */
enum class VpnState(val displayName: String) {
    IDLE("Not connected"),
    LOADING_CONFIG("Loading config"),
    ERROR_NO_CONFIG("Config missing"),
    INIT_VPN_SERVICE("Requesting VPN permission"),
    STARTING_HYSTERIA2("Starting Hysteria2 process"),
    CONNECTING_HYSTERIA2("Connecting Hysteria2 tunnel"),
    CONNECTED_HYSTERIA2("Connected — Hysteria2"),
    FALLBACK_YGGDRASIL("Hysteria2 failed, switching to Yggdrasil"),
    STARTING_YGGDRASIL("Starting Yggdrasil process"),
    CONNECTING_YGGDRASIL("Connecting Yggdrasil tunnel"),
    CONNECTED_YGGDRASIL("Connected — Yggdrasil"),
    SWITCHING_TO_HYSTERIA2("Switching to Hysteria2…"),
    SWITCHING_TO_YGGDRASIL("Switching to Yggdrasil…"),
    ERROR_ALL_FAILED("All tunnels unavailable"),
    DISCONNECTING("Disconnecting…");

    val isConnected: Boolean
        get() = this == CONNECTED_HYSTERIA2 || this == CONNECTED_YGGDRASIL

    val isError: Boolean
        get() = this == ERROR_NO_CONFIG || this == ERROR_ALL_FAILED

    val activeTunnel: String?
        get() = when (this) {
            CONNECTED_HYSTERIA2 -> "Hysteria2"
            CONNECTED_YGGDRASIL -> "Yggdrasil"
            else -> null
        }
}
