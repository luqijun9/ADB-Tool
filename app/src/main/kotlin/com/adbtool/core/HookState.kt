package com.adbtool.core

/**
 * system_server Hook 发布的实时运行状态快照。
 *
 * 通过比对当前系统的内核 bootId（/proc/sys/kernel/random/boot_id），
 * App 可 100% 区分“本次开机 Hook 真实存活”与“重启前残留在 Settings.Global 中的旧数据”。
 */
data class HookStateSnapshot(
    val bootId: String = "",
    val updatedAtEpochMs: Long = 0L,
    val apiVersion: Int = 0,
    val hookFingerprint: String = "",
    val hotReloadCount: Int = 0,
    val adbServiceHooked: Boolean = false,
    val wifiReceiverHooked: Boolean = false,
    val settingsProviderHooked: Boolean = false,
    val broadcastReceiverRegistered: Boolean = false,
    val liveTlsPort: Int = 0,
    /** 若当前处于锁屏倒计时，则为到期时的墙钟时间戳（epoch ms）；否则为 0 */
    val screenOffDeadlineEpochMs: Long = 0L,
    /** 最近一次心跳 Ping 的原样回显 Nonce，用于实时验证 system_server 响应 */
    val lastPingNonce: String = "",
) {
    val isAnyCoreHookActive: Boolean
        get() = settingsProviderHooked || wifiReceiverHooked

    fun isAliveForBoot(currentBootId: String): Boolean {
        if (currentBootId.isBlank() || bootId.isBlank()) return false
        return bootId == currentBootId && isAnyCoreHookActive
    }

    fun encode(): String {
        val lines = listOf(
            "bootId=${Codec.escape(bootId)}",
            "updatedAt=$updatedAtEpochMs",
            "apiVer=$apiVersion",
            "fp=${Codec.escape(hookFingerprint)}",
            "hotReload=$hotReloadCount",
            "adbSvc=${if (adbServiceHooked) 1 else 0}",
            "wifiRcv=${if (wifiReceiverHooked) 1 else 0}",
            "settingsProv=${if (settingsProviderHooked) 1 else 0}",
            "bcast=${if (broadcastReceiverRegistered) 1 else 0}",
            "tlsPort=$liveTlsPort",
            "deadline=$screenOffDeadlineEpochMs",
            "nonce=${Codec.escape(lastPingNonce)}",
        )
        return Codec.encodeBase64Url(lines.joinToString("\n"))
    }

    companion object {
        fun decode(raw: String?): HookStateSnapshot {
            if (raw.isNullOrBlank()) return HookStateSnapshot()
            val text = Codec.decodeBase64Url(raw) ?: return HookStateSnapshot()
            val m = Codec.parseKeyValues(text)
            return HookStateSnapshot(
                bootId = Codec.unescape(m["bootId"].orEmpty()),
                updatedAtEpochMs = m["updatedAt"]?.toLongOrNull() ?: 0L,
                apiVersion = m["apiVer"]?.toIntOrNull() ?: 0,
                hookFingerprint = Codec.unescape(m["fp"].orEmpty()),
                hotReloadCount = m["hotReload"]?.toIntOrNull() ?: 0,
                adbServiceHooked = m["adbSvc"] == "1",
                wifiReceiverHooked = m["wifiRcv"] == "1",
                settingsProviderHooked = m["settingsProv"] == "1",
                broadcastReceiverRegistered = m["bcast"] == "1",
                liveTlsPort = m["tlsPort"]?.toIntOrNull() ?: 0,
                screenOffDeadlineEpochMs = m["deadline"]?.toLongOrNull() ?: 0L,
                lastPingNonce = Codec.unescape(m["nonce"].orEmpty()),
            )
        }
    }
}

/**
 * 拦截/放行/定时关闭/热重载/广播控制的结构化审计事件。
 */
data class GuardEvent(
    val timestampMs: Long,
    val action: String,
    val caller: String,
    val detail: String,
    val screenOn: Boolean,
) {
    fun encodeLine(): String = listOf(
        timestampMs.toString(),
        Codec.escape(action),
        Codec.escape(caller),
        Codec.escape(detail),
        if (screenOn) "1" else "0",
    ).joinToString("|")

    companion object {
        const val MAX_EVENTS = 40

        const val ACTION_BLOCKED = "BLOCKED"
        const val ACTION_ROAM_KEPT = "ROAM_KEPT"
        const val ACTION_AUTO_REFRESH = "AUTO_REFRESH"
        const val ACTION_ALLOWED = "ALLOWED"
        const val ACTION_DELAYED_CLOSE = "DELAYED_CLOSE"
        const val ACTION_TIMER_ARMED = "TIMER_ARMED"
        const val ACTION_TIMER_CANCELED = "TIMER_CANCELED"
        const val ACTION_BROADCAST_EXEC = "BROADCAST_EXEC"
        const val ACTION_BROADCAST_DENIED = "BROADCAST_DENIED"
        const val ACTION_HOOK_READY = "HOOK_READY"
        const val ACTION_HOT_RELOADED = "HOT_RELOADED"
        const val ACTION_HOT_RELOAD_SKIPPED = "HOT_RELOAD_SKIPPED"

        fun encodeList(events: List<GuardEvent>): String =
            Codec.encodeBase64Url(events.takeLast(MAX_EVENTS).joinToString("\n") { it.encodeLine() })

        fun decodeList(raw: String?): List<GuardEvent> {
            if (raw.isNullOrBlank()) return emptyList()
            val text = Codec.decodeBase64Url(raw) ?: return emptyList()
            return text.lineSequence().mapNotNull { line ->
                if (line.isBlank()) return@mapNotNull null
                val parts = line.split("|")
                if (parts.size < 5) return@mapNotNull null
                GuardEvent(
                    timestampMs = parts[0].toLongOrNull() ?: 0L,
                    action = Codec.unescape(parts[1]),
                    caller = Codec.unescape(parts[2]),
                    detail = Codec.unescape(parts[3]),
                    screenOn = parts[4] == "1",
                )
            }.toList()
        }
    }
}
