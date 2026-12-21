package top.cbug.adbx.core

/**
 * 无线调试锁屏防关闭与延迟关闭的核心判定状态机（纯函数、无 Android 运行时依赖）。
 *
 * 设计背景与防御边界：
 * ① 解决的问题场景：
 *    - Android 11+ 原生 AdbDebuggingManager 在锁屏 Doze 导致 Wi-Fi 短暂休眠/断连，或双频/Mesh
 *      切换 BSSID 时，会立即把 Settings.Global.adb_wifi_enabled 写入 0；
 *    - ColorOS / Realme UI 等 OEM 系统的安全/省电守护也会在锁屏闲置一段时间后主动将
 *      adb_wifi_enabled 置 0。
 * ② 前置假设与保护边界：
 *    - 本模块自身发起的关闭（倒计时到期、App 内手动点击关闭、MacroDroid 广播关闭）通过
 *      `internalBypass = true` 始终放行，绝不自我死锁；
 *    - 用户亮屏状态下通过系统「设置 / 快捷磁贴 / 无线调试页 / adb shell」主动关闭无线调试时，
 *      若 `allowManualCloseWhenScreenOn = true` 则直接放行，避免与用户抢开关。
 * ③ 超时与异常兜底策略：
 *    - 在 `DELAY_AFTER_SCREEN_OFF` 模式下，如果 `AlarmManager` 定时关机因系统极度休眠未能准点触发，
 *      只要 `nowElapsedMs >= screenOffDeadlineElapsedMs`，后续任何关闭请求都会直接放行，
 *      确保不会出现“到了时间却永远关不掉”的死循环。
 */
object KeepAlivePolicy {

    enum class DisableDecision {
        /** 放行关闭请求 */
        ALLOW,
        /** 拦截：当前处于防关闭保护窗口内 */
        BLOCK_KEEP_ALIVE,
    }

    /**
     * Wi-Fi NETWORK_STATE_CHANGED 广播到达 AdbDebuggingManager 时的 BSSID 变更判定结果。
     *
     * ① 解决场景：AdbDebuggingManager 注册监听后会立刻收到粘性广播，或正常 Wi-Fi 状态更新时
     *    BSSID 根本未变（oldBssid == newBssid），以及刚开启无线调试时 mAdbConnectionInfo.mBssid
     *    尚未写入（oldBssid 为空）。旧逻辑把这些情况误判成“漫游更新失败”并写入虚假 BLOCKED 日志、
     *    吞掉系统正常广播。
     * ② 判断边界：仅当 oldBssid 非空且与 newBssid（忽略大小写与首尾空白）确实不同时，才视为真实漫游。
     * ③ 兜底策略：若开启了 allowBssidRoam，由调用方尝试同步写入 mBssid；同步失败时回退为拦截。
     */
    enum class BssidTransitionAction {
        /** BSSID 未变化或连接信息尚未初始化：直接放行原广播，不拦截、不记日志 */
        PASS_THROUGH,
        /** 真实发生 BSSID 漫游且允许漫游保持：尝试同步更新 mBssid 后放行 */
        UPDATE_AND_ALLOW,
        /** 真实发生 BSSID 漫游但未开启漫游保持：直接拦截防止系统关闭无线调试 */
        BLOCK_CHANGE,
    }

    data class DisableRequest(
        val callerPackage: String,
        val callingUid: Int,
        val isScreenInteractive: Boolean,
        val internalBypass: Boolean,
        val nowElapsedMs: Long,
        val screenOffDeadlineElapsedMs: Long?,
        val sourceReason: String = "",
    )

    private const val ROOT_UID = 0
    private const val SYSTEM_UID = 1000
    private const val SHELL_UID = 2000

    /**
     * 亮屏时被视为“用户主动操作界面”的调用方包名白名单。
     * 注意：不包括 `android`（system_server，承载 AdbDebuggingManager 自动关闭逻辑）
     * 以及 `com.oplus.battery` / `com.oplus.safecenter` / `com.oplus.athena` 等省电安全守护。
     */
    private val MANUAL_UI_PACKAGES = setOf(
        "com.android.settings",
        "com.android.systemui",
        "com.oplus.wirelesssettings",
        "com.android.shell",
        AdbxContract.PACKAGE_NAME,
    )

    fun evaluateDisable(config: AdbxConfig, req: DisableRequest): DisableDecision {
        // 1. 自身显式放行通道（倒计时到期 / App 按钮 / 外部合法广播）
        if (req.internalBypass) return DisableDecision.ALLOW

        // 2. 总开关未启用，完全透传系统行为
        if (!config.guardEnabled) return DisableDecision.ALLOW

        // 3. 亮屏且调用方为用户交互界面或 adb shell，默认放行手动关闭
        if (req.isScreenInteractive && config.allowManualCloseWhenScreenOn) {
            if (isManualInteractiveCaller(req.callerPackage, req.callingUid)) {
                return DisableDecision.ALLOW
            }
        }

        // 4. 永不自动关闭模式：拦截所有系统/后台/锁屏自动关闭
        if (config.closePolicy == ClosePolicy.NEVER_AUTO_CLOSE) {
            return DisableDecision.BLOCK_KEEP_ALIVE
        }

        // 5. 锁屏延迟关闭模式：
        //    - 亮屏时出现非手动调用方（如 AdbDebuggingManager 因 Wi-Fi BSSID 波动尝试关闭），
        //      只要防关闭总开关开启就拦截；
        //    - 锁屏时检查截止时间：未到截止时间（或截止时间尚未初始化）一律拦截；
        //      已到达或超过截止时间则放行，作为 AlarmManager 异常时的兜底补偿。
        if (req.isScreenInteractive) {
            return DisableDecision.BLOCK_KEEP_ALIVE
        }
        val deadline = req.screenOffDeadlineElapsedMs
        return if (deadline != null && req.nowElapsedMs >= deadline) {
            DisableDecision.ALLOW
        } else {
            DisableDecision.BLOCK_KEEP_ALIVE
        }
    }

    /**
     * 计算锁屏瞬间应当设定的自动关闭截止时间（elapsedRealtime 毫秒）。
     * 返回 null 表示当前配置不需要设定锁屏自动关闭闹钟。
     */
    fun computeScreenOffDeadline(config: AdbxConfig, screenOffElapsedMs: Long): Long? {
        if (!config.guardEnabled) return null
        if (config.closePolicy != ClosePolicy.DELAY_AFTER_SCREEN_OFF) return null
        val minutes = config.screenOffDelayMinutes.coerceIn(
            AdbxConfig.MIN_DELAY_MINUTES,
            AdbxConfig.MAX_DELAY_MINUTES,
        )
        return screenOffElapsedMs + minutes * 60_000L
    }

    /**
     * 判断外部广播（MacroDroid / Tasker / adb am broadcast）是否通过权限与密钥校验。
     */
    fun verifyBroadcastAccess(config: AdbxConfig, incomingToken: String?): Boolean {
        if (!config.broadcastControlEnabled) return false
        val expected = config.broadcastToken.trim()
        if (expected.isEmpty()) return true
        return incomingToken?.trim() == expected
    }

    /**
     * 判断 API 102 热重载是否应该执行。
     *
     * ① 解决场景：仅修改 App Compose UI / 资源重装 APK 时，若盲目触发热重载会把整包 Dex
     *    重复映射到 system_server 匿名内存中导致内存累积；
     * ② 判断边界：比对当前运行代的 BuildConfig.HOOK_FINGERPRINT 与新安装 APK 的 meta-data 指纹，
     *    完全一致时返回 false 跳过热重载；
     * ③ 兜底策略：任一方指纹为空或读取失败时返回 true 放行热重载，绝不漏掉系统 Hook 更新。
     */
    fun shouldHotReloadForFingerprint(
        runningFingerprint: String?,
        installedFingerprint: String?,
    ): Boolean {
        val current = runningFingerprint?.trim().orEmpty()
        val installed = installedFingerprint?.trim().orEmpty()
        if (current.isEmpty() || installed.isEmpty()) return true
        return current != installed
    }

    /**
     * 评估 Wi-Fi BSSID 变更处理策略（纯函数，便于单测验证全部边界条件）。
     */
    fun evaluateBssidTransition(
        oldBssid: String?,
        newBssid: String?,
        allowBssidRoam: Boolean,
    ): BssidTransitionAction {
        val prev = oldBssid?.trim().orEmpty()
        val next = newBssid?.trim().orEmpty()
        // 连接信息尚未记录旧 BSSID（刚开启无线调试），或 BSSID 实际未变化，均不属于漫游断连场景
        if (prev.isEmpty() || next.isEmpty() || prev.equals(next, ignoreCase = true)) {
            return BssidTransitionAction.PASS_THROUGH
        }
        return if (allowBssidRoam) {
            BssidTransitionAction.UPDATE_AND_ALLOW
        } else {
            BssidTransitionAction.BLOCK_CHANGE
        }
    }

    /**
     * 规范化 system_server Hook 发布的无线调试 TLS 端口值。
     *
     * ① 解决场景：AOSP AdbService.setAdbEnabled(false, WIFI) 不会回调 broadcastPortInfo(-1)，
     *    导致关闭无线调试后旧端口残留在快照里，再次开启时 UI 瞬间展示上次旧端口。
     * ② 判断边界：只要无线调试开关为关闭，或端口不在 1024..65535 合法范围，一律归零（0）。
     */
    fun normalizeTlsPort(port: Int?, wirelessEnabled: Boolean): Int {
        if (!wirelessEnabled) return 0
        val p = port ?: return 0
        return if (p in AdbxConfig.MIN_PORT..AdbxConfig.MAX_PORT) p else 0
    }

    /**
     * 兼容 MacroDroid / Tasker 多种 Extra 类型解析布尔值（Boolean / Int / String）。
     */
    fun parseFlexibleBoolean(raw: Any?): Boolean? = when (raw) {
        is Boolean -> raw
        is Number -> raw.toInt() != 0
        is String -> when (raw.trim().lowercase()) {
            "1", "true", "on", "yes", "enable", "enabled" -> true
            "0", "false", "off", "no", "disable", "disabled" -> false
            else -> null
        }
        else -> null
    }

    private fun isManualInteractiveCaller(pkg: String, uid: Int): Boolean {
        if (uid == SHELL_UID) return true
        if (pkg in MANUAL_UI_PACKAGES) return true
        // root (0) 直接通过 adb shell su 调 settings put 往往不带包名，亮屏下放行
        if (uid == ROOT_UID && pkg.isBlank()) return true
        // system_server (1000) 且包名为 android 或空代表系统框架内部自动行为，不视为手动关闭
        if (uid == SYSTEM_UID && (pkg.isBlank() || pkg == "android")) return false
        return false
    }
}
