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
 * 与旧版不同，不依赖在 Android 15 Realme UI 上已不存在的 `dumpsys adb` tls_port 文本，
 * 而是结合：
 * 1. `system_server` AdbService.getAdbWirelessPort() 发布的实时 TLS 端口；
 * 2. `ss -tlnp` 实测 `adbd` 进程真正 LISTEN 中的 TCP 端口集合；
 * 3. `getprop service.adb.tcp.port` 固定端口属性。
 */
object AdbInspector {

    data class ResolvedPorts(
        val tlsPort: Int?,
        val tcpPort: Int?,
        val tcpListeningVerified: Boolean,
        val allAdbdPorts: List<Int>,
    )

    private val SS_PORT_REGEX = Regex("""(?:[\d.*:\[\]]+):(\d{2,5})\s""")

    /**
     * 解析 `ss -tlnp | grep adbd` 输出，提取 adbd 实际正在 LISTEN 的合法端口号。
     * 示例行：
     *   LISTEN 0 4 *:5555 *:* users:(("adbd",pid=28042,fd=15))
     *   LISTEN 0 4 :::33163 :::* users:(("adbd",pid=28042,fd=24))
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
     * 综合 TLS 开关、Hook 端口、TCP 属性与 adbd 真实监听端口，得出唯一无歧义的端口状态。
     */
    fun resolveLivePorts(
        tlsEnabled: Boolean,
        hookTlsPort: Int,
        tcpPropPort: Int?,
        adbdListeningPorts: List<Int>,
    ): ResolvedPorts {
        val hasSocketTruth = adbdListeningPorts.isNotEmpty()

        val verifiedTcp = tcpPropPort != null && (!hasSocketTruth || tcpPropPort in adbdListeningPorts)
        val effectiveTcpPort = if (tcpPropPort != null && (!hasSocketTruth || verifiedTcp)) {
            tcpPropPort
        } else {
            null
        }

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
            tcpListeningVerified = tcpPropPort != null && hasSocketTruth && tcpPropPort in adbdListeningPorts,
            allAdbdPorts = adbdListeningPorts,
        )
    }

    /**
     * 通过官方 ConnectivityManager.LinkProperties 读取当前 Wi-Fi 的局域网 IPv4 地址。
     * 无需 Root、无需正则解析 ip/ifconfig，耗时 <1ms。
     */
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
     * 获取当前真正已连接的 Wi-Fi SSID；未连接时严格返回空字符串，绝不用附近扫描列表冒充。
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
