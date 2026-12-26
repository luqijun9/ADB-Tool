package com.adbtool.core

/**
 * 锁屏后的无线调试自动关闭策略。
 */
enum class ClosePolicy(val code: String) {
    /** 锁屏后按指定分钟数倒计时，到期且仍处于锁屏状态时自动关闭 */
    DELAY_AFTER_SCREEN_OFF("delay"),

    /** 永不自动关闭（持续拦截系统/OEM/断网引发的自动关闭，仅放行手动关闭与广播关闭） */
    NEVER_AUTO_CLOSE("never");

    companion object {
        fun fromCode(code: String?): ClosePolicy =
            entries.firstOrNull { it.code == code } ?: DELAY_AFTER_SCREEN_OFF
    }
}

/**
 * ADB_X v2 唯一权威配置模型。
 *
 * 使用纯 Kotlin 序列化编解码（不依赖 org.json 或第三方序列化库），
 * 以保证在 JVM 单元测试、App 进程与 system_server Xposed Hook 进程中行为 100% 一致。
 */
data class AdbxConfig(
    /** 总开关：是否启用防关闭 / 延迟关闭保护 */
    val guardEnabled: Boolean = true,
    /** 关闭策略：延迟关闭 或 永不自动关闭 */
    val closePolicy: ClosePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF,
    /** 锁屏后延迟关闭时长（分钟），仅 DELAY_AFTER_SCREEN_OFF 生效，范围 1..1440 */
    val screenOffDelayMinutes: Int = 60,
    /** 同 Wi-Fi 下 2.4G/5G/Mesh BSSID 漫游时同步更新 BSSID，避免系统断连无线调试 */
    val allowBssidRoam: Boolean = true,
    /** Wi-Fi 断连恢复、IP 变更或 BSSID 漫游后短暂重开 TLS 以刷新 mDNS，避免电脑端断连后无法自动重连 */
    val autoRefreshOnNetworkChange: Boolean = true,
    /** 屏幕点亮时允许用户通过系统设置/快捷开关/Shell 手动关闭无线调试 */
    val allowManualCloseWhenScreenOn: Boolean = true,
    /** 是否允许 MacroDroid / Tasker 等外部应用通过广播控制无线调试 */
    val broadcastControlEnabled: Boolean = true,
    /** 可选外部广播校验密钥；留空表示免密钥，非空时广播必须携带一致的 token extra */
    val broadcastToken: String = "",
    /** 固定 TCP 模式的默认目标端口（1024..65535） */
    val fixedTcpPort: Int = 5555,
    /** 刷新/开启无线调试后是否自动复制连接地址到剪贴板 */
    val autoCopyAddress: Boolean = false,
) {
    fun normalized(): AdbxConfig = copy(
        screenOffDelayMinutes = screenOffDelayMinutes.coerceIn(MIN_DELAY_MINUTES, MAX_DELAY_MINUTES),
        fixedTcpPort = fixedTcpPort.coerceIn(MIN_PORT, MAX_PORT),
        broadcastToken = broadcastToken.trim(),
    )

    fun encode(): String {
        val n = normalized()
        val pairs = listOf(
            "v=2",
            "guard=${if (n.guardEnabled) 1 else 0}",
            "policy=${n.closePolicy.code}",
            "delay=${n.screenOffDelayMinutes}",
            "roam=${if (n.allowBssidRoam) 1 else 0}",
            "autoRefresh=${if (n.autoRefreshOnNetworkChange) 1 else 0}",
            "manualOn=${if (n.allowManualCloseWhenScreenOn) 1 else 0}",
            "bcast=${if (n.broadcastControlEnabled) 1 else 0}",
            "token=${Codec.escape(n.broadcastToken)}",
            "tcpPort=${n.fixedTcpPort}",
            "autoCopy=${if (n.autoCopyAddress) 1 else 0}",
        )
        return Codec.encodeBase64Url(pairs.joinToString("\n"))
    }

    companion object {
        const val MIN_DELAY_MINUTES = 1
        const val MAX_DELAY_MINUTES = 1440
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535

        fun decode(raw: String?): AdbxConfig {
            if (raw.isNullOrBlank()) return AdbxConfig()
            val text = Codec.decodeBase64Url(raw) ?: return AdbxConfig()
            val map = Codec.parseKeyValues(text)
            return AdbxConfig(
                guardEnabled = map["guard"] != "0",
                closePolicy = ClosePolicy.fromCode(map["policy"]),
                screenOffDelayMinutes = map["delay"]?.toIntOrNull() ?: 60,
                allowBssidRoam = map["roam"] != "0",
                autoRefreshOnNetworkChange = map["autoRefresh"] != "0",
                allowManualCloseWhenScreenOn = map["manualOn"] != "0",
                broadcastControlEnabled = map["bcast"] != "0",
                broadcastToken = Codec.unescape(map["token"].orEmpty()),
                fixedTcpPort = map["tcpPort"]?.toIntOrNull() ?: 5555,
                autoCopyAddress = map["autoCopy"] == "1",
            ).normalized()
        }
    }
}
