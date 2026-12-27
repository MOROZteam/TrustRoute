package com.example.vpn

import com.example.engine.RouteAction
import com.example.engine.RouteProtocol

data class TrustTunnelProfile(
    val id: Long = 0,
    val name: String,
    val hostname: String,
    val address: String = "", // optional explicit IP:port override
    val port: Int = 443,
    val customSni: String = "",
    val username: String = "",
    val password: String = "",
    val hasIpv6: Boolean = false,
    val skipVerification: Boolean = false,
    val certificateDerBase64: String = "", // Base64 of concatenated DER certs from tt:// tag 0x08
    val usePadding: Boolean = true,
    val dnsServer: String = "1.1.1.1",
    val isActive: Boolean = false
) {
    val effectiveHost: String
        get() {
            val trimmedAddr = address.trim()
            if (trimmedAddr.isEmpty()) return hostname.trim()
            return TrustTunnelProtocolClient.parseHostAndPort(trimmedAddr, port).first.ifBlank { hostname.trim() }
        }

    val effectivePort: Int
        get() {
            val trimmedAddr = address.trim()
            if (trimmedAddr.isEmpty()) return port
            return TrustTunnelProtocolClient.parseHostAndPort(trimmedAddr, port).second
        }

    val effectiveSni: String
        get() = customSni.trim().ifBlank { hostname.trim() }
}

enum class OperatingMode {
    VPN,
    LOCAL_PROXY
}

data class LocalProxyConfig(
    val socksPort: Int = 10808,
    val httpPort: Int = 10809,
    val allowLan: Boolean = false
) {
    val bindHost: String get() = if (allowLan) "0.0.0.0" else "127.0.0.1"
    val displayHost: String get() = if (allowLan) "0.0.0.0" else "127.0.0.1"
    val socksEndpoint: String get() = "$displayHost:$socksPort"
    val httpEndpoint: String get() = "$displayHost:$httpPort"
}

sealed interface VpnConnectionState {
    data object Disconnected : VpnConnectionState
    data class Connecting(
        val profileName: String,
        val mode: OperatingMode = OperatingMode.VPN
    ) : VpnConnectionState
    data class Connected(
        val profileName: String,
        val endpoint: String,
        val connectedSinceMs: Long,
        val mode: OperatingMode = OperatingMode.VPN,
        val socksEndpoint: String? = null,
        val httpEndpoint: String? = null
    ) : VpnConnectionState
    data class Error(val message: String) : VpnConnectionState
}

enum class LogLevel {
    ALL,
    PROXY_ONLY,
    ERRORS_ONLY
}

data class LogSettings(
    val enabled: Boolean = true,
    val level: LogLevel = LogLevel.ALL,
    val logDns: Boolean = true,
    val maxEntries: Int = 250,
    val showSpeedInNotification: Boolean = true
)

enum class VpnDnsMode {
    AUTO,
    TUNNEL_ONLY,
    DIRECT_FIRST,
    OFF
}

data class VpnDnsSettings(
    val dnsMode: VpnDnsMode = VpnDnsMode.AUTO,
    val customDnsServer: String = "",
    val sniffingEnabled: Boolean = true,
    val resolveViaServer: Boolean = true
) {
    companion object {
        val PRESET_SERVERS: List<String> = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "77.88.88.8")

        fun isValidIpLiteral(raw: String): Boolean {
            val s = raw.trim()
            if (s.isEmpty()) return false
            if ('.' in s && ':' !in s) {
                val parts = s.split('.')
                if (parts.size != 4) return false
                return parts.all { part ->
                    part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } &&
                        (part.toIntOrNull()?.let { it in 0..255 } == true)
                }
            }
            if (':' in s) {
                return TrustTunnelProtocolClient.isIpv6Literal(s)
            }
            return false
        }
    }
}

data class VpnTrafficStats(
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val proxyTxBytes: Long = 0L,
    val proxyRxBytes: Long = 0L,
    val directTxBytes: Long = 0L,
    val directRxBytes: Long = 0L,
    val proxyTxSpeed: Long = 0L,
    val proxyRxSpeed: Long = 0L,
    val directTxSpeed: Long = 0L,
    val directRxSpeed: Long = 0L,
    val proxiedFlows: Int = 0,
    val directFlows: Int = 0,
    val blockedFlows: Int = 0,
    val activeTcpFlows: Int = 0,
    val activeUdpFlows: Int = 0
) {
    val hasActiveSpeed: Boolean
        get() = proxyTxSpeed > 0L || proxyRxSpeed > 0L || directTxSpeed > 0L || directRxSpeed > 0L
}

data class LiveConnectionLog(
    val id: Long,
    val timestampMs: Long,
    val targetHost: String,
    val dstIp: String,
    val dstPort: Int,
    val protocol: RouteProtocol,
    val action: RouteAction,
    val matchedRule: String,
    val sniDetected: Boolean = false
)

data class EndpointProbeResult(
    val success: Boolean,
    val rttMs: Long,
    val statusLine: String,
    val tlsInfo: String = "",
    val error: String? = null
)
