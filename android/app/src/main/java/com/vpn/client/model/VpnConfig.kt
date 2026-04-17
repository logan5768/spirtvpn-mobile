package com.vpn.client.model

/**
 * Parsed VPN tunnel configs received from the provision server.
 */
data class VpnConfig(
    val hysteria2: Hysteria2Config,
    val yggdrasil: YggdrasilConfig
)

data class Hysteria2Config(
    val server: String,
    val auth: String,
    val sni: String
)

data class YggdrasilConfig(
    val peers: List<String>,
    val proxyHost: String,
    val proxyPort: Int
)
