package top.cbug.adbx.data

import android.content.Context
import android.content.Intent
import android.provider.Settings
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import top.cbug.adbx.core.AdbxConfig
import top.cbug.adbx.core.AdbxContract
import top.cbug.adbx.core.BootId
import top.cbug.adbx.core.GuardEvent
import top.cbug.adbx.core.HookStateSnapshot

/**
 * UI 与快捷磁贴共用的完整实时状态模型（全程零 Root 即可读取）。
 */
data class LiveAdbState(
    val hookAlive: Boolean = false,
    val hookPingVerified: Boolean = false,
    val hookState: HookStateSnapshot = HookStateSnapshot(),
    val wirelessTlsEnabled: Boolean = false,
    val tlsPort: Int? = null,
    val fixedTcpPort: Int? = null,
    val lanIp: String = "",
    val wifiSsid: String = "",
    val recentEvents: List<GuardEvent> = emptyList(),
) {
    /** 优先展示固定 TCP 端口（若已开启），否则展示实时 TLS 端口 */
    val preferredConnectPort: Int?
        get() = fixedTcpPort ?: tlsPort

    val preferredConnectAddress: String
        get() {
            val port = preferredConnectPort ?: return ""
            return if (lanIp.isNotBlank()) "$lanIp:$port" else ""
        }
}

/**
 * ADB Tool 单一权威数据仓库。
 *
 * 架构边界：
 * - 所有常规能力（读取/保存配置、心跳检测、开关无线调试、查看/清空日志、读取 TLS/TCP 端口与 LAN IP）
 *   完全免 Root，直连 `system_server` API 102 Hook（signature 权限保护）；
 * - 仅「开启/关闭固定 TCP 端口」按需使用 Root（受 Android 15 SELinux `adbd_config_prop` neverallow 限制）。
 */
object AdbRepository {

    private const val LOCAL_PREFS = "adbx_v2_prefs"
    private const val LOCAL_KEY_CONFIG = "config_b64"

    fun loadConfig(context: Context): AdbxConfig {
        val globalRaw = runCatching {
            Settings.Global.getString(context.contentResolver, AdbxContract.GLOBAL_KEY_CONFIG)
        }.getOrNull()
        if (!globalRaw.isNullOrBlank()) {
            return AdbxConfig.decode(globalRaw)
        }
        val localRaw = context.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
            .getString(LOCAL_KEY_CONFIG, null)
        return AdbxConfig.decode(localRaw)
    }

    /**
     * 通过 signature 权限广播直达 `system_server` 保存配置（零 Root、1ms 生效）。
     * 返回 true 表示 `system_server` 已回写 Settings.Global 并确认一致。
     */
    suspend fun saveConfig(context: Context, config: AdbxConfig): Boolean = withContext(Dispatchers.IO) {
        val normalized = config.normalized()
        val encoded = normalized.encode()
        context.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(LOCAL_KEY_CONFIG, encoded)
            .apply()

        runCatching {
            context.sendBroadcast(
                Intent(AdbxContract.ACTION_INTERNAL_SAVE_CONFIG)
                    .setPackage(AdbxContract.SYSTEM_PACKAGE)
                    .putExtra(AdbxContract.EXTRA_CONFIG_B64, encoded),
            )
        }
        repeat(8) {
            delay(45)
            val current = runCatching {
                Settings.Global.getString(context.contentResolver, AdbxContract.GLOBAL_KEY_CONFIG)
            }.getOrNull()
            if (current == encoded) return@withContext true
        }
        false
    }

    fun readHookState(context: Context): HookStateSnapshot {
        val raw = runCatching {
            Settings.Global.getString(context.contentResolver, AdbxContract.GLOBAL_KEY_HOOK_STATE)
        }.getOrNull()
        return HookStateSnapshot.decode(raw)
    }

    fun isHookAliveNow(context: Context): Boolean =
        readHookState(context).isAliveForBoot(BootId.current())

    fun readEvents(context: Context): List<GuardEvent> {
        val raw = runCatching {
            Settings.Global.getString(context.contentResolver, AdbxContract.GLOBAL_KEY_EVENTS)
        }.getOrNull()
        return GuardEvent.decodeList(raw).reversed()
    }

    fun isWirelessAdbEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
    }.getOrDefault(false)

    /**
     * 向 system_server 发送一次性随机数 Ping 并等待回显，实测 API 102 Hook 是否在线响应。
     */
    suspend fun pingHook(context: Context): Boolean = withContext(Dispatchers.IO) {
        val nonce = UUID.randomUUID().toString().take(8)
        runCatching {
            context.sendBroadcast(
                Intent(AdbxContract.ACTION_INTERNAL_PING)
                    .setPackage(AdbxContract.SYSTEM_PACKAGE)
                    .putExtra(AdbxContract.EXTRA_NONCE, nonce),
            )
        }
        repeat(8) {
            delay(45)
            val snap = readHookState(context)
            if (snap.isAliveForBoot(BootId.current()) && snap.lastPingNonce == nonce) {
                return@withContext true
            }
        }
        false
    }

    /**
     * 零 Root 全量实时探测：Hook 存活、TLS 开关与端口、固定 TCP 属性、LAN IP、Wi-Fi SSID 与日志。
     */
    suspend fun inspectLiveState(context: Context, withPing: Boolean = false): LiveAdbState =
        withContext(Dispatchers.IO) {
            val pingOk = if (withPing) pingHook(context) else false
            val hookSnap = readHookState(context)
            val hookAlive = hookSnap.isAliveForBoot(BootId.current())

            val tlsEnabled = isWirelessAdbEnabled(context)
            // 非 Root 直接 getprop 读取 service.adb.tcp.port（adbd_config_prop 允许普通进程读）
            val tcpPropRaw = RootShell.execSh("getprop service.adb.tcp.port", 1_500L).output
            val tcpPropPort = AdbInspector.parseValidPortProp(tcpPropRaw)

            val resolved = AdbInspector.resolveLivePorts(
                tlsEnabled = tlsEnabled,
                hookTlsPort = if (hookAlive) hookSnap.liveTlsPort else 0,
                tcpPropPort = tcpPropPort,
                adbdListeningPorts = emptyList(),
            )

            LiveAdbState(
                hookAlive = hookAlive,
                hookPingVerified = pingOk || (hookAlive && hookSnap.lastPingNonce.isNotBlank()),
                hookState = hookSnap,
                wirelessTlsEnabled = tlsEnabled,
                tlsPort = resolved.tlsPort,
                fixedTcpPort = resolved.tcpPort,
                lanIp = AdbInspector.getWifiLanIp(context),
                wifiSsid = AdbInspector.getConnectedWifiSsid(context),
                recentEvents = readEvents(context),
            )
        }

    /**
     * 开关无线调试（TLS）：通过 signature 权限广播直达 `system_server`，零 Root、自动走 bypass。
     */
    suspend fun setWirelessAdb(
        context: Context,
        enabled: Boolean,
        source: String = "adb_tool_ui",
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            context.sendBroadcast(
                Intent(AdbxContract.ACTION_INTERNAL_SET_WIRELESS)
                    .setPackage(AdbxContract.SYSTEM_PACKAGE)
                    .putExtra(AdbxContract.EXTRA_ENABLED, enabled)
                    .putExtra(AdbxContract.EXTRA_SOURCE, source),
            )
        }
        repeat(8) {
            delay(65)
            if (isWirelessAdbEnabled(context) == enabled) return@withContext true
        }
        false
    }

    /**
     * 开启固定 TCP 端口模式（按需请求 Root）。
     * Android 15 SELinux 限制 system_server 无法写入 service.adb.tcp.port (adbd_config_prop)，
     * 因此本操作按需调用 su 修改属性并重启 adbd，并用 ss -tlnp 与 getprop 双重校验结果。
     */
    suspend fun enableFixedTcpPort(port: Int): Boolean = withContext(Dispatchers.IO) {
        if (port !in AdbxConfig.MIN_PORT..AdbxConfig.MAX_PORT) return@withContext false
        if (!RootShell.hasRoot(forceRefresh = true)) return@withContext false

        val cmd = "(resetprop service.adb.tcp.port $port 2>/dev/null || setprop service.adb.tcp.port $port) " +
            "&& (setprop ctl.restart adbd 2>/dev/null || (stop adbd; start adbd))"
        RootShell.execSu(cmd, 5_000L)

        repeat(10) {
            delay(250)
            val prop = AdbInspector.parseValidPortProp(
                RootShell.execSu("getprop service.adb.tcp.port", 1_000L).output,
            )
            val ports = AdbInspector.parseAdbdListeningPorts(
                RootShell.execSu("ss -tlnp 2>/dev/null | grep adbd", 1_500L).output,
            )
            if (prop == port && (ports.isEmpty() || port in ports)) {
                return@withContext true
            }
        }
        false
    }

    /**
     * 关闭固定 TCP 端口模式，切回纯 TLS 无线调试（按需请求 Root）。
     */
    suspend fun disableFixedTcpPort(previousPort: Int? = null): Boolean = withContext(Dispatchers.IO) {
        if (!RootShell.hasRoot(forceRefresh = true)) return@withContext false

        val cmd = "(resetprop service.adb.tcp.port -1 2>/dev/null || setprop service.adb.tcp.port -1) " +
            "&& (setprop ctl.restart adbd 2>/dev/null || (stop adbd; start adbd))"
        RootShell.execSu(cmd, 5_000L)

        repeat(8) {
            delay(250)
            val prop = AdbInspector.parseValidPortProp(
                RootShell.execSu("getprop service.adb.tcp.port", 1_000L).output,
            )
            if (prop == null) {
                if (previousPort == null) return@withContext true
                val ports = AdbInspector.parseAdbdListeningPorts(
                    RootShell.execSu("ss -tlnp 2>/dev/null | grep adbd", 1_500L).output,
                )
                if (previousPort !in ports) return@withContext true
            }
        }
        false
    }

    suspend fun clearEvents(context: Context): Unit = withContext(Dispatchers.IO) {
        runCatching {
            context.sendBroadcast(
                Intent(AdbxContract.ACTION_INTERNAL_CLEAR_LOGS)
                    .setPackage(AdbxContract.SYSTEM_PACKAGE),
            )
        }
        delay(100)
    }
}
