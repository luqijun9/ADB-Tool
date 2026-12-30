package com.adbtool.data

import android.content.Context
import android.content.Intent
import android.provider.Settings
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.adbtool.core.AdbxConfig
import com.adbtool.core.AdbxContract
import com.adbtool.core.BootId
import com.adbtool.core.GuardEvent
import com.adbtool.core.HookStateSnapshot
import com.adbtool.core.PairedAdbDevice

enum class OpenWirelessSettingsResult {
    /** 已通过 system_server 直达系统「无线调试」页面 */
    DIRECT_WIRELESS,

    /** Hook 未激活，已降级打开系统「开发者选项」 */
    FALLBACK_DEV_OPTIONS,

    /** 系统设置跳转失败 */
    FAILED,
}

/**
 * UI 与快捷磁贴共用的完整实时状态模型。
 */
data class LiveAdbState(
    val hasRoot: Boolean = false,
    val hookAlive: Boolean = false,
    val hookPingVerified: Boolean = false,
    val hookState: HookStateSnapshot = HookStateSnapshot(),
    /** 权威无线调试（TLS）开关：Settings.Global.adb_wifi_enabled == 1 */
    val wirelessTlsEnabled: Boolean = false,
    /** 实时 TLS 端口（仅当无线调试开启且经 Hook 或 ss 实测获得） */
    val tlsPort: Int? = null,
    /** 固定 TCP 端口（仅当经 Root + ss -tlnp 实测验证正在 LISTEN 才非空） */
    val fixedTcpPort: Int? = null,
    val fixedTcpVerified: Boolean = false,
    /** 原始 service.adb.tcp.port 属性值（仅供诊断，不代表一定在监听） */
    val rawTcpPropPort: Int? = null,
    val lanIp: String = "",
    val wifiSsid: String = "",
    val pairedDevices: List<PairedAdbDevice> = emptyList(),
    val recentEvents: List<GuardEvent> = emptyList(),
) {
    /**
     * 主连接端口优先展示原生无线调试（TLS）实时端口；
     * 仅当 TLS 未开或端口暂未取得、且固定 TCP 经实测监听中时，才回退展示固定 TCP 端口。
     */
    val primaryPort: Int?
        get() = tlsPort ?: fixedTcpPort

    val primaryAddress: String
        get() {
            val port = primaryPort ?: return ""
            return if (lanIp.isNotBlank()) "$lanIp:$port" else ""
        }

    val isPrimaryFromFixedTcp: Boolean
        get() = tlsPort == null && fixedTcpPort != null
}

/**
 * ADB Tool 单一权威数据仓库。
 *
 * 权限分工：
 * - 核心能力（配置读写、开关无线调试、锁屏防关闭/延迟关闭、心跳检测、日志、TLS 端口与 LAN IP）
 *   完全免 Root，直连 `system_server` API 102 Hook；
 * - 固定 TCP 端口（切换 `service.adb.tcp.port` + `ss -tlnp` 监听校验）依赖 Root，
 *   无 Root 时相关设置项置灰不可用。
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

    fun readPairedDevices(context: Context): List<PairedAdbDevice> {
        val raw = runCatching {
            Settings.Global.getString(context.contentResolver, AdbxContract.GLOBAL_KEY_PAIRED_DEVICES)
        }.getOrNull()
        return PairedAdbDevice.decodeList(raw)
    }

    fun isWirelessAdbEnabled(context: Context): Boolean = runCatching {
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
    }.getOrDefault(false)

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

    suspend fun inspectLiveState(
        context: Context,
        withPing: Boolean = false,
        forceRootProbe: Boolean = false,
    ): LiveAdbState = withContext(Dispatchers.IO) {
        val hasRoot = RootShell.hasRoot(forceRefresh = forceRootProbe)
        val pingOk = if (withPing) pingHook(context) else false
        val hookSnap = readHookState(context)
        val hookAlive = hookSnap.isAliveForBoot(BootId.current())

        val tlsEnabled = isWirelessAdbEnabled(context)
        val tcpPropRaw = RootShell.execSh("getprop service.adb.tcp.port", 1_500L).output
        val tcpPropPort = AdbInspector.parseValidPortProp(tcpPropRaw)

        // 仅在拥有 Root 时用 ss -tlnp 实测 adbd 正在 LISTEN 的端口真值；
        // 无 Root 时 hasSocketTruth=false，绝不把可能残留的 service.adb.tcp.port 渲染为“固定 TCP 运行中”。
        val ssResult = if (hasRoot) {
            RootShell.execSu("ss -tlnp 2>/dev/null | grep adbd", 2_000L)
        } else {
            null
        }
        val listeningPorts = if (ssResult != null && ssResult.isSuccess) {
            AdbInspector.parseAdbdListeningPorts(ssResult.output)
        } else {
            emptyList()
        }
        val hasSocketTruth = ssResult != null && (ssResult.exitCode == 0 || ssResult.exitCode == 1)

        val resolved = AdbInspector.resolveLivePorts(
            tlsEnabled = tlsEnabled,
            hookTlsPort = if (hookAlive) hookSnap.liveTlsPort else 0,
            tcpPropPort = tcpPropPort,
            adbdListeningPorts = listeningPorts,
            hasSocketTruth = hasSocketTruth,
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
            rawTcpPropPort = resolved.tcpPropPort,
            lanIp = AdbInspector.getWifiLanIp(context),
            wifiSsid = AdbInspector.getConnectedWifiSsid(context),
            pairedDevices = if (hookAlive) readPairedDevices(context) else emptyList(),
            recentEvents = readEvents(context),
        )
    }

    suspend fun setWirelessAdb(
        context: Context,
        enabled: Boolean,
        source: String = "adb_tool_ui",
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isHookAliveNow(context)) return@withContext false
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

    suspend fun unpairDevice(context: Context, fingerprint: String): Boolean = withContext(Dispatchers.IO) {
        val fp = fingerprint.trim()
        if (fp.isEmpty() || !isHookAliveNow(context)) return@withContext false
        runCatching {
            context.sendBroadcast(
                Intent(AdbxContract.ACTION_INTERNAL_UNPAIR_DEVICE)
                    .setPackage(AdbxContract.SYSTEM_PACKAGE)
                    .putExtra(AdbxContract.EXTRA_FINGERPRINT, fp),
            )
        }
        repeat(10) {
            delay(65)
            val devices = readPairedDevices(context)
            if (devices.none { it.fingerprint == fp }) return@withContext true
        }
        false
    }

    fun openSystemWirelessDebugging(context: Context, hookAlive: Boolean): OpenWirelessSettingsResult {
        if (hookAlive) {
            val sent = runCatching {
                context.sendBroadcast(
                    Intent(AdbxContract.ACTION_INTERNAL_OPEN_WIRELESS_SETTINGS)
                        .setPackage(AdbxContract.SYSTEM_PACKAGE),
                )
                true
            }.getOrDefault(false)
            if (sent) return OpenWirelessSettingsResult.DIRECT_WIRELESS
        }
        val devOpened = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrDefault(false)
        if (devOpened) return OpenWirelessSettingsResult.FALLBACK_DEV_OPTIONS
        return OpenWirelessSettingsResult.FAILED
    }
}
