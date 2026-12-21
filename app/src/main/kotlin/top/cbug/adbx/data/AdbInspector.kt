package top.cbug.adbx.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address

/**
 * 纯函数优先的 ADB 端口与网络状态解析器。
 *
 * 状态真实性铁律：
 * 1. 无线调试（TLS）端口只采信 `system_server` Hook 上报的实时端口，或经 Root `ss -tlnp`
 *    实测 `adbd` 正在 LISTEN 的端口；未激活且无 Root 时返回 null，绝不拿其他属性凑数。
 * 2. 固定 TCP 端口只有在经过真实监听验证（`socketVerified == true` 且 `tcpPropPort in adbdListeningPorts`）
 *    时才认定为“固定 TCP 运行中”；绝不盲信可能残留的 `getprop service.adb.tcp.port`。
 */
object AdbInspector {

    data class ResolvedPorts(
        val tlsPort: Int?,
        val tcpPort: Int?,
        val tcpListeningVerified: Boolean,
        val tcpPropPort: Int?,
        val allAdbdPorts: List<Int>,
    )

    private val SS_PORT_REGEX = Regex("""(?:[\d.*:\[\]]+):(\d{2,5})\s""")

    /**
     * 解析 `ss -tlnp | grep adbd` 输出，提取 adbd 实际正在 LISTEN 的合法端口号。
     */
    fun parseAdbdListeningPorts(ssOutput: String): List<Int> {
        if (ssOutput.isBlank()) return emptyList()
        val ports = linkedSetOf<Int>()
        for (line in ssOutput.lineSequence()) {
            if (!line.contains("adbd")) continue
            if (!line.contains("LISTEN", ignoreCase = true)) continue
            val m = SS_PORT_REGEX.find(line) ?: continue
            val p = m.groupValues[1].toIntOrNull() ?: continue
            if (p in 1024..65535) {
                ports.add(p)
            }
        }
        return ports.toList().sorted()
    }

    /**
     * 解析 `getprop service.adb.tcp.port` 输出，过滤 0 / -1 / 非法端口。
     */
    fun parseValidPortProp(raw: String?): Int? {
        val p = raw?.trim()?.toIntOrNull() ?: return null
        return if (p in 1024..65535) p else null
    }

    /**
     * 综合 TLS 开关、Hook 端口、TCP 属性与 adbd 真实监听端口，得出准确无虚报的端口状态。
     *
     * @param hasSocketTruth 是否通过 Root `ss -tlnp` 成功采集到了实时监听端口真值。
     *   当 `hasSocketTruth == false`（如无 Root）时，绝不把未验证的 `tcpPropPort` 当成正在监听的固定 TCP。
     */
    fun resolveLivePorts(
        tlsEnabled: Boolean,
        hookTlsPort: Int,
        tcpPropPort: Int?,
        adbdListeningPorts: List<Int>,
        hasSocketTruth: Boolean = adbdListeningPorts.isNotEmpty(),
    ): ResolvedPorts {
        val verifiedTcp = hasSocketTruth && tcpPropPort != null && tcpPropPort in adbdListeningPorts
        val effectiveTcpPort = if (verifiedTcp) tcpPropPort else null

        val effectiveTlsPort = if (!tlsEnabled) {
            null
        } else {
            val validHookPort = hookTlsPort.takeIf { it in 1024..65535 && it != effectiveTcpPort }
            when {
                validHookPort != null && (!hasSocketTruth || validHookPort in adbdListeningPorts) -> validHookPort
                hasSocketTruth -> adbdListeningPorts.firstOrNull { it != effectiveTcpPort }
                else -> validHookPort
            }
        }

        return ResolvedPorts(
            tlsPort = effectiveTlsPort,
            tcpPort = effectiveTcpPort,
            tcpListeningVerified = verifiedTcp,
            tcpPropPort = tcpPropPort,
            allAdbdPorts = adbdListeningPorts,
        )
    }

    /**
     * 通过官方 ConnectivityManager.LinkProperties 读取当前 Wi-Fi 的局域网 IPv4 地址。
     */
    @Suppress("DEPRECATION")
    fun getWifiLanIp(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return ""
        val networks = runCatching {
            val active = cm.activeNetwork
            val all = cm.allNetworks.toList()
            if (active != null) listOf(active) + all.filter { it != active } else all
        }.getOrDefault(emptyList())

        for (net in networks) {
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val lp = runCatching { cm.getLinkProperties(net) }.getOrNull() ?: continue
            val ipv4 = lp.linkAddresses
                .mapNotNull { it.address as? Inet4Address }
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            val host = ipv4?.hostAddress
            if (!host.isNullOrBlank()) return host
        }
        return ""
    }

    /**
     * 获取当前真正已连接的 Wi-Fi SSID；未连接时严格返回空字符串。
     */
    @Suppress("DEPRECATION")
    fun getConnectedWifiSsid(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val active = cm.activeNetwork
            val caps = active?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                val info = caps.transportInfo as? WifiInfo
                val ssid = cleanSsid(info?.ssid)
                if (ssid.isNotEmpty()) return ssid
            }
        }
        val wm = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return ""
        val info = runCatching { wm.connectionInfo }.getOrNull() ?: return ""
        if (info.networkId == -1) return ""
        return cleanSsid(info.ssid)
    }

    fun cleanSsid(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val s = raw.trim().removeSurrounding("\"").trim()
        if (s.isBlank() || s == "<unknown ssid>" || s == "0x" || s.equals("null", ignoreCase = true)) {
            return ""
        }
        return s
    }
}
