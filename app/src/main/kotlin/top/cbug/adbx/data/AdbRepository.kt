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
 * UI 与自动化组件共用的完整实时状态模型。
 */
data class LiveAdbState(
    val hasRoot: Boolean = false,
    val hookAlive: Boolean = false,
    val hookPingVerified: Boolean = false,
    val hookState: HookStateSnapshot = HookStateSnapshot(),
    val wirelessTlsEnabled: Boolean = false,
    val tlsPort: Int? = null,
    val fixedTcpPort: Int? = null,
    val fixedTcpVerified: Boolean = false,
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
 * ADB Tool 单一权威数据仓库（配置持久化、实时状态探测、无线调试与固定端口控制）。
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
     * 持久化配置并同步到 system_server。
     *
     * 优先走 signature 权限保护的 `ACTION_INTERNAL_SAVE_CONFIG`（发给 `android`，零 Root、零延迟）；
     * 若 Hook 未激活或回读未匹配，则降级通过 Root `settings put global` 写入。
     */
    suspend fun saveConfig(context: Context, config: AdbxConfig): Boolean = withContext(Dispatchers.IO) {
        val normalized = config.normalized()
        val encoded = normalized.encode()
        context.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(LOCAL_KEY_CONFIG, encoded)
            .apply()

        if (isHookAliveNow(context)) {
            runCatching {
                context.sendBroadcast(
                    Intent(AdbxContract.ACTION_INTERNAL_SAVE_CONFIG)
                        .setPackage(AdbxContract.SYSTEM_PACKAGE)
                        .putExtra(AdbxContract.EXTRA_CONFIG_B64, encoded),
                )
            }
            repeat(6) {
                delay(50)
                val current = runCatching {
                    Settings.Global.getString(context.contentResolver, AdbxContract.GLOBAL_KEY_CONFIG)
                }.getOrNull()
                if (current == encoded) return@withContext true
            }
        }

        val ok = if (RootShell.hasRoot()) {
            val r = RootShell.execSu("settings put global ${AdbxContract.GLOBAL_KEY_CONFIG} $encoded", 3_000L)
            r.isSuccess
        } else {
            false
        }
        runCatching {
            context.sendBroadcast(
                Intent(AdbxContract.ACTION_INTERNAL_RELOAD_CONFIG)
                    .setPackage(AdbxContract.SYSTEM_PACKAGE),
            )
        }
        ok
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

    suspend fun inspectLiveState(context: Context, withPing: Boolean = false): LiveAdbState =
        withContext(Dispatchers.IO) {
            val hasRoot = RootShell.hasRoot()
            val pingOk = if (withPing) pingHook(context) else false
            val hookSnap = readHookState(context)
            val hookAlive = hookSnap.isAliveForBoot(BootId.current())

            val tlsEnabled = isWirelessAdbEnabled(context)
            val tcpPropRaw = if (hasRoot) {
                RootShell.execSu("getprop service.adb.tcp.port", 1_500L).output
            } else {
                RootShell.execSh("getprop service.adb.tcp.port", 1_500L).output
            }
            val tcpPropPort = AdbInspector.parseValidPortProp(tcpPropRaw)

            val listeningPorts = if (hasRoot) {
                val ss = RootShell.execSu("ss -tlnp 2>/dev/null | grep adbd", 2_000L)
                AdbInspector.parseAdbdListeningPorts(ss.output)
            } else {
                emptyList()
            }

            val resolved = AdbInspector.resolveLivePorts(
                tlsEnabled = tlsEnabled,
                hookTlsPort = if (hookAlive) hookSnap.liveTlsPort else 0,
                tcpPropPort = tcpPropPort,
                adbdListeningPorts = listeningPorts,
            )

            LiveAdbState(
                hasRoot = hasRoot,
                hookAlive = hookAlive,
                hookPingVerified = pingOk || (hookAlive && hookSnap.lastPingNonce.isNotBlank()),
                hookState = hookSnap,
                wirelessTlsEnabled = tlsEnabled,
                tlsPort = resolved.tlsPort,
                fixedTcpPort = resolved.tcpPort,
                fixedTcpVerified = resolved.tcpListeningVerified,
                lanIp = AdbInspector.getWifiLanIp(context),
                wifiSsid = AdbInspector.getConnectedWifiSsid(context),
                recentEvents = readEvents(context),
            )
        }

    /**
     * 开关无线调试（TLS）。
     * 优先走签名保护的 `ACTION_INTERNAL_SET_WIRELESS` 直达 `system_server`（零 Root，自动 bypass）；
     * 若 Hook 未激活则通过 Root `settings put global` 兜底并回读验证。
     */
    suspend fun setWirelessAdb(
        context: Context,
        enabled: Boolean,
        source: String = "adb_tool_ui",
    ): Boolean = withContext(Dispatchers.IO) {
        if (isHookAliveNow(context)) {
            runCatching {
                context.sendBroadcast(
                    Intent(AdbxContract.ACTION_INTERNAL_SET_WIRELESS)
                        .setPackage(AdbxContract.SYSTEM_PACKAGE)
                        .putExtra(AdbxContract.EXTRA_ENABLED, enabled)
                        .putExtra(AdbxContract.EXTRA_SOURCE, source),
                )
            }
            repeat(6) {
                delay(70)
                if (isWirelessAdbEnabled(context) == enabled) return@withContext true
            }
        }

        if (!RootShell.hasRoot()) return@withContext false
        val value = if (enabled) "1" else "0"
        val res = RootShell.execSu("settings put global adb_wifi_enabled $value", 2_500L)
        if (!res.isSuccess) return@withContext false
        delay(150)
        isWirelessAdbEnabled(context) == enabled
    }

    suspend fun enableFixedTcpPort(port: Int): Boolean = withContext(Dispatchers.IO) {
        if (port !in AdbxConfig.MIN_PORT..AdbxConfig.MAX_PORT) return@withContext false
        if (!RootShell.hasRoot()) return@withContext false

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

    suspend fun disableFixedTcpPort(previousPort: Int? = null): Boolean = withContext(Dispatchers.IO) {
        if (!RootShell.hasRoot()) return@withContext false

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
        if (isHookAliveNow(context)) {
            runCatching {
                context.sendBroadcast(
                    Intent(AdbxContract.ACTION_INTERNAL_CLEAR_LOGS)
                        .setPackage(AdbxContract.SYSTEM_PACKAGE),
                )
            }
            delay(100)
        } else if (RootShell.hasRoot()) {
            RootShell.execSu("settings delete global ${AdbxContract.GLOBAL_KEY_EVENTS}", 2_000L)
        }
    }
}
