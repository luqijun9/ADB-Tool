package com.adbtool.core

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

    /**
     * Wi-Fi 连接状态快照（供纯函数评估网络变动与状态分裂自愈）。
     */
    data class WifiNetworkSnapshot(
        val connected: Boolean = false,
        val bssid: String = "",
        val ssid: String = "",
        val lanIp: String = "",
    )

    /**
     * Wi-Fi 网络状态变化或就绪时的无线调试自愈/刷新动作。
     */
    enum class WifiRecoveryAction {
        /** 无需操作 */
        NONE,
        /** 修复状态分裂：Settings.Global.adb_wifi_enabled=1 但 AdbDebuggingManager 未激活（如开机早期拦截导致） */
        RECOVER_SPLIT_STATE,
        /** Wi-Fi 从断连/休眠恢复后软重开 TLS，刷新 mDNS 公告 */
        BOUNCE_AFTER_DISCONNECT,
        /** 局域网 IPv4 变化后软重开 TLS，刷新 mDNS 公告 */
        BOUNCE_ON_IP_CHANGE,
        /** Mesh/双频 BSSID 漫游后软重开 TLS，换端口并重发 mDNS 使电脑端自动回连 */
        BOUNCE_ON_BSSID_ROAM,
    }

    /**
     * 外部「切换无线调试」广播基于实测状态的执行动作。
     *
     * ① 解决场景：仅读取 Settings.Global.adb_wifi_enabled 反相会在两类场景下误操作：
     *    - 状态分裂/假开启（Settings=1 但 AdbDebuggingManager 未激活或无有效 TLS 端口），
     *      用户以为未开启并发送切换广播，旧逻辑却反向写 0 彻底关闭；
     *    - 处于 0→350ms→1 自动软重开瞬态窗口内，Settings 临时为 0，旧逻辑会误判为开启并撞车。
     * ② 判断边界：优先尊重进行中的软重开窗口（视为原开启态→取消并关闭）；
     *    其余仅在 Settings=1 且实测异常时升级为软重开恢复，健康开启态正常关闭，关闭态正常开启。
     */
    enum class ToggleBroadcastAction {
        /** 当前处于关闭态：直接开启无线调试 */
        ENABLE,
        /** 当前开关位为 1 但底层未真正运行：执行 0→1 软重开恢复而非反向关闭 */
        RECOVER_BY_BOUNCE,
        /** 当前确实在运行（或处于 0→1 软重开窗口中）：正常关闭无线调试 */
        DISABLE,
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
     * 评估 Wi-Fi 连接就绪/变动时是否需要执行无线调试软重开（0 → 1）以自愈或刷新 mDNS。
     *
     * ① 解决场景：
     *    - 开机/软重启早期 Wi-Fi 尚未就绪，AdbDebuggingManager 尝试写 adb_wifi_enabled=0 被模块拦截后，
     *      会留下 Settings=1 但 AdbDebuggingManager.mAdbWifiEnabled=false 的半残分裂状态；
     *    - Mesh/多频 BSSID 漫游或 Wi-Fi 休眠重连后，若原有 TCP 连接被网络震断且 adbd 未换端口重发 mDNS，
     *      电脑端 adb（openscreen mDNS 缓存）不会主动重连旧端口。
     * ② 前置假设与保护边界：
     *    - 仅在无线调试开关已开启且当前 Wi-Fi 已连接并具备有效 BSSID 时才触发；
     *    - 受冷却窗口（cooldownMs）约束，防止弱网/AP 抖动导致无限循环重启 adbd；
     *    - 状态分裂自愈（RECOVER_SPLIT_STATE）不受 autoRefreshOnNetworkChange 开关限制，
     *      因为它是修复模块拦截引发的系统内部状态不一致；其余网络变动刷新受该开关控制。
     * ③ 兜底策略：若反射读取 debuggingManagerActive 失败（传入 null），不会误判为分裂，仅按正常网络变动评估。
     */
    fun evaluateWifiRecovery(
        config: AdbxConfig,
        wirelessEnabled: Boolean,
        debuggingManagerActive: Boolean?,
        previous: WifiNetworkSnapshot?,
        current: WifiNetworkSnapshot,
        nowElapsedMs: Long,
        lastBounceElapsedMs: Long,
        cooldownMs: Long,
    ): WifiRecoveryAction {
        if (!wirelessEnabled || !current.connected) return WifiRecoveryAction.NONE
        val currBssid = current.bssid.trim()
        if (currBssid.isEmpty()) return WifiRecoveryAction.NONE

        val inCooldown = lastBounceElapsedMs > 0L && (nowElapsedMs - lastBounceElapsedMs) < cooldownMs
        if (inCooldown) return WifiRecoveryAction.NONE

        // 1. 最高优先级：检测并自愈 Settings=1 但 AdbDebuggingManager 未激活的状态分裂
        if (debuggingManagerActive == false) {
            return WifiRecoveryAction.RECOVER_SPLIT_STATE
        }

        if (!config.guardEnabled || !config.autoRefreshOnNetworkChange) {
            return WifiRecoveryAction.NONE
        }

        val prev = previous ?: return WifiRecoveryAction.NONE

        // 2. Wi-Fi 从断连/休眠恢复连上
        if (!prev.connected) {
            return WifiRecoveryAction.BOUNCE_AFTER_DISCONNECT
        }

        // 3. 局域网 IPv4 地址变化（旧 mDNS 公告已失效）
        val prevIp = prev.lanIp.trim()
        val currIp = current.lanIp.trim()
        if (prevIp.isNotEmpty() && currIp.isNotEmpty() && prevIp != currIp) {
            return WifiRecoveryAction.BOUNCE_ON_IP_CHANGE
        }

        // 4. BSSID 漫游（Mesh/双频切换，电脑旧 TCP 易断且不会自动重连旧缓存端口）
        val prevBssid = prev.bssid.trim()
        if (prevBssid.isNotEmpty() && !prevBssid.equals(currBssid, ignoreCase = true)) {
            return WifiRecoveryAction.BOUNCE_ON_BSSID_ROAM
        }

        return WifiRecoveryAction.NONE
    }

    /**
     * 判断执行自动软重开前，当前 AP BSSID 是否安全可执行（或可自动加入同 SSID 信任列表）。
     *
     * ① 解决场景：AOSP AdbDebuggingHandler.verifyWifiNetwork 仅按 BSSID 校验 AdbKeyStore，
     *    同 SSID 的 Mesh 节点/另一频段 AP 若未单独信任过，直接 0→1 软重开会触发确认弹窗并把开关置 0。
     * ② 安全边界：
     *    - 若 BSSID 本身已在信任列表，直接允许；
     *    - 若未在信任列表，**仅当**允许漫游保持且新旧 SSID 均非空且完全一致（确属同一 Wi-Fi 下的 AP 切换）
     *      时才允许先写入信任列表再软重开；绝不自动信任陌生 SSID。
     */
    fun shouldTrustBssidForBounce(
        isAlreadyTrusted: Boolean?,
        allowBssidRoam: Boolean,
        previousSsid: String?,
        currentSsid: String?,
    ): Boolean {
        if (isAlreadyTrusted == true) return true
        if (!allowBssidRoam) return false
        val prev = previousSsid?.trim().orEmpty()
        val curr = currentSsid?.trim().orEmpty()
        return prev.isNotEmpty() && curr.isNotEmpty() && prev == curr
    }

    /**
     * 判断收到外部「开启无线调试」广播时，若开关本来已是开启状态，是否需要升级为 0→1 软重开。
     *
     * ① 解决场景：
     *    - 当设备处于状态分裂、端口未就绪，或无线调试长时间空挂后电脑 TCP 被 NAT/省电静默踢断
     *      （实测当前无任何已连接客户端，Windows openscreen mDNS 不会主动重连旧端口）时，
     *      重复写入 adb_wifi_enabled=1 会被 AOSP 视为无变化而空返回；
     *    - 同时在已有电脑正常连接时，绝不能无条件断连正在调试的会话（除非显式 force_refresh=true）。
     * ② 判断边界：仅当无线调试原本已开启，且满足「显式要求 force_refresh=true」「状态分裂」
     *    「当前无有效 TLS 端口」或「实测当前无任何已连接客户端（hasConnectedClient == false）」四者之一时
     *    执行软重开。
     * ③ 兜底策略：若反射读取已连接客户端失败（hasConnectedClient == null），不因未知态贸然打断连接。
     */
    fun shouldBounceOnEnableBroadcast(
        wasWirelessEnabled: Boolean,
        forceRefreshExtra: Boolean,
        debuggingManagerActive: Boolean?,
        liveTlsPort: Int,
        hasConnectedClient: Boolean? = null,
    ): Boolean {
        if (!wasWirelessEnabled) return false
        if (forceRefreshExtra) return true
        if (debuggingManagerActive == false) return true
        if (normalizeTlsPort(liveTlsPort, wirelessEnabled = true) == 0) return true
        return hasConnectedClient == false
    }

    /**
     * 评估外部「切换无线调试」广播（ACTION_TOGGLE_WIRELESS_ADB）基于实测状态的执行动作。
     */
    fun evaluateToggleBroadcast(
        wirelessSettingEnabled: Boolean,
        bounceInProgress: Boolean,
        debuggingManagerActive: Boolean?,
        liveTlsPort: Int,
    ): ToggleBroadcastAction {
        if (bounceInProgress) return ToggleBroadcastAction.DISABLE
        if (!wirelessSettingEnabled) return ToggleBroadcastAction.ENABLE
        if (debuggingManagerActive == false) return ToggleBroadcastAction.RECOVER_BY_BOUNCE
        if (normalizeTlsPort(liveTlsPort, wirelessEnabled = true) == 0) {
            return ToggleBroadcastAction.RECOVER_BY_BOUNCE
        }
        return ToggleBroadcastAction.DISABLE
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
