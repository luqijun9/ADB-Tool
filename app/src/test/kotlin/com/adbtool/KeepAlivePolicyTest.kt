package com.adbtool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.adbtool.core.AdbxConfig
import com.adbtool.core.ClosePolicy
import com.adbtool.core.KeepAlivePolicy
import com.adbtool.core.KeepAlivePolicy.DisableDecision
import com.adbtool.core.KeepAlivePolicy.DisableRequest

class KeepAlivePolicyTest {

    @Test
    fun internalBypassAlwaysAllowsEvenInNeverAutoCloseMode() {
        val cfg = AdbxConfig(guardEnabled = true, closePolicy = ClosePolicy.NEVER_AUTO_CLOSE)
        val decision = KeepAlivePolicy.evaluateDisable(
            cfg,
            DisableRequest(
                callerPackage = "android",
                callingUid = 1000,
                isScreenInteractive = false,
                internalBypass = true,
                nowElapsedMs = 1_000L,
                screenOffDeadlineElapsedMs = 999_999L,
            ),
        )
        assertEquals(DisableDecision.ALLOW, decision)
    }

    @Test
    fun guardDisabledAlwaysAllows() {
        val cfg = AdbxConfig(guardEnabled = false, closePolicy = ClosePolicy.NEVER_AUTO_CLOSE)
        val decision = KeepAlivePolicy.evaluateDisable(
            cfg,
            DisableRequest(
                callerPackage = "android",
                callingUid = 1000,
                isScreenInteractive = false,
                internalBypass = false,
                nowElapsedMs = 1_000L,
                screenOffDeadlineElapsedMs = null,
            ),
        )
        assertEquals(DisableDecision.ALLOW, decision)
    }

    @Test
    fun screenOnManualUiCallerIsAllowedByDefault() {
        val cfg = AdbxConfig(
            guardEnabled = true,
            closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF,
            allowManualCloseWhenScreenOn = true,
        )
        for (pkg in listOf("com.android.settings", "com.android.systemui", "com.oplus.wirelesssettings")) {
            val decision = KeepAlivePolicy.evaluateDisable(
                cfg,
                DisableRequest(
                    callerPackage = pkg,
                    callingUid = 1000,
                    isScreenInteractive = true,
                    internalBypass = false,
                    nowElapsedMs = 10_000L,
                    screenOffDeadlineElapsedMs = null,
                ),
            )
            assertEquals("Expected ALLOW for $pkg", DisableDecision.ALLOW, decision)
        }
    }

    @Test
    fun screenOnBackgroundSystemCallerIsBlocked() {
        val cfg = AdbxConfig(
            guardEnabled = true,
            closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF,
            allowManualCloseWhenScreenOn = true,
        )
        for (pkg in listOf("android", "com.oplus.battery", "com.oplus.safecenter")) {
            val decision = KeepAlivePolicy.evaluateDisable(
                cfg,
                DisableRequest(
                    callerPackage = pkg,
                    callingUid = 1000,
                    isScreenInteractive = true,
                    internalBypass = false,
                    nowElapsedMs = 10_000L,
                    screenOffDeadlineElapsedMs = null,
                ),
            )
            assertEquals("Expected BLOCK for $pkg", DisableDecision.BLOCK_KEEP_ALIVE, decision)
        }
    }

    @Test
    fun screenOffBlocksBeforeDeadlineAndAllowsAfterDeadline() {
        val cfg = AdbxConfig(
            guardEnabled = true,
            closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF,
            screenOffDelayMinutes = 30,
        )
        val deadline = KeepAlivePolicy.computeScreenOffDeadline(cfg, screenOffElapsedMs = 100_000L)
        assertEquals(100_000L + 30 * 60_000L, deadline)

        // 未到截止时间：拦截
        val before = KeepAlivePolicy.evaluateDisable(
            cfg,
            DisableRequest(
                callerPackage = "android",
                callingUid = 1000,
                isScreenInteractive = false,
                internalBypass = false,
                nowElapsedMs = deadline!! - 1L,
                screenOffDeadlineElapsedMs = deadline,
            ),
        )
        assertEquals(DisableDecision.BLOCK_KEEP_ALIVE, before)

        // 达到/超过截止时间：兜底放行
        val after = KeepAlivePolicy.evaluateDisable(
            cfg,
            DisableRequest(
                callerPackage = "android",
                callingUid = 1000,
                isScreenInteractive = false,
                internalBypass = false,
                nowElapsedMs = deadline,
                screenOffDeadlineElapsedMs = deadline,
            ),
        )
        assertEquals(DisableDecision.ALLOW, after)
    }

    @Test
    fun neverAutoCloseDoesNotArmDeadline() {
        val cfg = AdbxConfig(guardEnabled = true, closePolicy = ClosePolicy.NEVER_AUTO_CLOSE)
        assertNull(KeepAlivePolicy.computeScreenOffDeadline(cfg, 10_000L))
    }

    @Test
    fun broadcastTokenAndFlexibleBooleanValidation() {
        val openCfg = AdbxConfig(broadcastControlEnabled = true, broadcastToken = "")
        assertTrue(KeepAlivePolicy.verifyBroadcastAccess(openCfg, null))

        val securedCfg = AdbxConfig(broadcastControlEnabled = true, broadcastToken = "secret123")
        assertFalse(KeepAlivePolicy.verifyBroadcastAccess(securedCfg, null))
        assertFalse(KeepAlivePolicy.verifyBroadcastAccess(securedCfg, "wrong"))
        assertTrue(KeepAlivePolicy.verifyBroadcastAccess(securedCfg, "secret123"))

        val disabledCfg = AdbxConfig(broadcastControlEnabled = false, broadcastToken = "")
        assertFalse(KeepAlivePolicy.verifyBroadcastAccess(disabledCfg, null))

        assertEquals(true, KeepAlivePolicy.parseFlexibleBoolean(true))
        assertEquals(true, KeepAlivePolicy.parseFlexibleBoolean(1))
        assertEquals(true, KeepAlivePolicy.parseFlexibleBoolean("ON"))
        assertEquals(false, KeepAlivePolicy.parseFlexibleBoolean(0))
        assertEquals(false, KeepAlivePolicy.parseFlexibleBoolean("false"))
        assertNull(KeepAlivePolicy.parseFlexibleBoolean("maybe"))
    }

    @Test
    fun selectiveHotReloadFingerprintDecision() {
        // 指纹完全一致（仅改 UI / 资源）：跳过热重载
        assertFalse(KeepAlivePolicy.shouldHotReloadForFingerprint("a1b2c3d4e5f60708", "a1b2c3d4e5f60708"))
        assertFalse(KeepAlivePolicy.shouldHotReloadForFingerprint("  a1b2c3d4  ", "a1b2c3d4"))

        // 指纹发生变化（修改了 xposed/ 或 core/ 或 META-INF/xposed/）：放行热重载
        assertTrue(KeepAlivePolicy.shouldHotReloadForFingerprint("a1b2c3d4e5f60708", "1122334455667788"))

        // 任一指纹缺失/读取失败：兜底放行热重载，绝不漏掉系统 Hook 更新
        assertTrue(KeepAlivePolicy.shouldHotReloadForFingerprint(null, "a1b2c3d4"))
        assertTrue(KeepAlivePolicy.shouldHotReloadForFingerprint("a1b2c3d4", null))
        assertTrue(KeepAlivePolicy.shouldHotReloadForFingerprint("a1b2c3d4", ""))
    }

    @Test
    fun bssidTransitionPassesThroughWhenUnchangedOrUninitialized() {
        // 刚开启无线调试时 oldBssid 尚未写入，或粘性广播 BSSID 未变（含大小写差异）：一律放行，绝不误拦截
        assertEquals(
            KeepAlivePolicy.BssidTransitionAction.PASS_THROUGH,
            KeepAlivePolicy.evaluateBssidTransition(null, "aa:bb:cc:dd:ee:ff", allowBssidRoam = true),
        )
        assertEquals(
            KeepAlivePolicy.BssidTransitionAction.PASS_THROUGH,
            KeepAlivePolicy.evaluateBssidTransition("", "aa:bb:cc:dd:ee:ff", allowBssidRoam = false),
        )
        assertEquals(
            KeepAlivePolicy.BssidTransitionAction.PASS_THROUGH,
            KeepAlivePolicy.evaluateBssidTransition("aa:bb:cc:dd:ee:ff", "AA:BB:CC:DD:EE:FF", allowBssidRoam = true),
        )
        assertEquals(
            KeepAlivePolicy.BssidTransitionAction.PASS_THROUGH,
            KeepAlivePolicy.evaluateBssidTransition("aa:bb:cc:dd:ee:ff", "aa:bb:cc:dd:ee:ff", allowBssidRoam = false),
        )
    }

    @Test
    fun bssidTransitionHandlesRealRoamAccordingToConfig() {
        // 真实 BSSID 切换且允许漫游保持：同步更新 mBssid 后放行
        assertEquals(
            KeepAlivePolicy.BssidTransitionAction.UPDATE_AND_ALLOW,
            KeepAlivePolicy.evaluateBssidTransition("aa:bb:cc:dd:ee:01", "aa:bb:cc:dd:ee:02", allowBssidRoam = true),
        )
        // 真实 BSSID 切换但关闭漫游保持：拦截防止断开无线调试
        assertEquals(
            KeepAlivePolicy.BssidTransitionAction.BLOCK_CHANGE,
            KeepAlivePolicy.evaluateBssidTransition("aa:bb:cc:dd:ee:01", "aa:bb:cc:dd:ee:02", allowBssidRoam = false),
        )
    }

    @Test
    fun normalizeTlsPortClearsPortWhenWirelessDisabledOrInvalid() {
        assertEquals(0, KeepAlivePolicy.normalizeTlsPort(45643, wirelessEnabled = false))
        assertEquals(0, KeepAlivePolicy.normalizeTlsPort(-1, wirelessEnabled = true))
        assertEquals(0, KeepAlivePolicy.normalizeTlsPort(0, wirelessEnabled = true))
        assertEquals(0, KeepAlivePolicy.normalizeTlsPort(80, wirelessEnabled = true))
        assertEquals(0, KeepAlivePolicy.normalizeTlsPort(70000, wirelessEnabled = true))
        assertEquals(0, KeepAlivePolicy.normalizeTlsPort(null, wirelessEnabled = true))
        assertEquals(45643, KeepAlivePolicy.normalizeTlsPort(45643, wirelessEnabled = true))
    }

    @Test
    fun wifiRecoveryDetectsSplitStateEvenWhenAutoRefreshDisabled() {
        val cfg = AdbxConfig(guardEnabled = true, autoRefreshOnNetworkChange = false)
        val curr = KeepAlivePolicy.WifiNetworkSnapshot(
            connected = true,
            bssid = "10:9f:4f:2f:34:0f",
            ssid = "YANG",
            lanIp = "192.168.2.104",
        )
        // 开机早期拦截导致 Settings=1 但 AdbDebuggingManager.mAdbWifiEnabled=false：必须自愈
        assertEquals(
            KeepAlivePolicy.WifiRecoveryAction.RECOVER_SPLIT_STATE,
            KeepAlivePolicy.evaluateWifiRecovery(
                config = cfg,
                wirelessEnabled = true,
                debuggingManagerActive = false,
                previous = null,
                current = curr,
                nowElapsedMs = 30_000L,
                lastBounceElapsedMs = 0L,
                cooldownMs = 15_000L,
            ),
        )
        // 冷却期内禁止重复触发，防止死循环
        assertEquals(
            KeepAlivePolicy.WifiRecoveryAction.NONE,
            KeepAlivePolicy.evaluateWifiRecovery(
                config = cfg,
                wirelessEnabled = true,
                debuggingManagerActive = false,
                previous = null,
                current = curr,
                nowElapsedMs = 35_000L,
                lastBounceElapsedMs = 30_000L,
                cooldownMs = 15_000L,
            ),
        )
    }

    @Test
    fun wifiRecoveryHandlesDisconnectIpChangeAndBssidRoam() {
        val cfg = AdbxConfig(guardEnabled = true, autoRefreshOnNetworkChange = true)
        val base = KeepAlivePolicy.WifiNetworkSnapshot(
            connected = true,
            bssid = "10:9f:4f:2f:34:0f",
            ssid = "YANG",
            lanIp = "192.168.2.104",
        )

        // 1. 断连恢复
        assertEquals(
            KeepAlivePolicy.WifiRecoveryAction.BOUNCE_AFTER_DISCONNECT,
            KeepAlivePolicy.evaluateWifiRecovery(
                config = cfg,
                wirelessEnabled = true,
                debuggingManagerActive = true,
                previous = base.copy(connected = false),
                current = base,
                nowElapsedMs = 50_000L,
                lastBounceElapsedMs = 0L,
                cooldownMs = 15_000L,
            ),
        )

        // 2. 局域网 IP 变化
        assertEquals(
            KeepAlivePolicy.WifiRecoveryAction.BOUNCE_ON_IP_CHANGE,
            KeepAlivePolicy.evaluateWifiRecovery(
                config = cfg,
                wirelessEnabled = true,
                debuggingManagerActive = true,
                previous = base,
                current = base.copy(lanIp = "192.168.2.108"),
                nowElapsedMs = 50_000L,
                lastBounceElapsedMs = 0L,
                cooldownMs = 15_000L,
            ),
        )

        // 3. Mesh/双频 BSSID 漫游（与 22:22:03 真实断连场景完全一致）
        assertEquals(
            KeepAlivePolicy.WifiRecoveryAction.BOUNCE_ON_BSSID_ROAM,
            KeepAlivePolicy.evaluateWifiRecovery(
                config = cfg,
                wirelessEnabled = true,
                debuggingManagerActive = true,
                previous = base,
                current = base.copy(bssid = "00:dd:b6:e9:fe:80"),
                nowElapsedMs = 50_000L,
                lastBounceElapsedMs = 0L,
                cooldownMs = 15_000L,
            ),
        )

        // 4. BSSID 仅大小写不同、IP 未变：不误触发
        assertEquals(
            KeepAlivePolicy.WifiRecoveryAction.NONE,
            KeepAlivePolicy.evaluateWifiRecovery(
                config = cfg,
                wirelessEnabled = true,
                debuggingManagerActive = true,
                previous = base,
                current = base.copy(bssid = "10:9F:4F:2F:34:0F"),
                nowElapsedMs = 50_000L,
                lastBounceElapsedMs = 0L,
                cooldownMs = 15_000L,
            ),
        )

        // 5. 关闭 autoRefreshOnNetworkChange 开关时不触发网络变动软重开
        assertEquals(
            KeepAlivePolicy.WifiRecoveryAction.NONE,
            KeepAlivePolicy.evaluateWifiRecovery(
                config = cfg.copy(autoRefreshOnNetworkChange = false),
                wirelessEnabled = true,
                debuggingManagerActive = true,
                previous = base,
                current = base.copy(bssid = "00:dd:b6:e9:fe:80"),
                nowElapsedMs = 50_000L,
                lastBounceElapsedMs = 0L,
                cooldownMs = 15_000L,
            ),
        )
    }

    @Test
    fun trustBssidForBounceEnforcesSameSsidSecurityBoundary() {
        // 已在系统信任列表的 BSSID 始终允许
        assertTrue(
            KeepAlivePolicy.shouldTrustBssidForBounce(
                isAlreadyTrusted = true,
                allowBssidRoam = false,
                previousSsid = "HomeA",
                currentSsid = "OfficeB",
            ),
        )
        // 未信任但允许漫游且同 SSID（Mesh/双频 AP）：允许同步信任
        assertTrue(
            KeepAlivePolicy.shouldTrustBssidForBounce(
                isAlreadyTrusted = false,
                allowBssidRoam = true,
                previousSsid = "YANG",
                currentSsid = "YANG",
            ),
        )
        // 跨到不同 SSID 且未受信任：严格拒绝，绝不自动信任陌生 Wi-Fi
        assertFalse(
            KeepAlivePolicy.shouldTrustBssidForBounce(
                isAlreadyTrusted = false,
                allowBssidRoam = true,
                previousSsid = "YANG",
                currentSsid = "CafeFreeWiFi",
            ),
        )
        // 关闭漫游保持或 SSID 缺失时拒绝自动加信任
        assertFalse(
            KeepAlivePolicy.shouldTrustBssidForBounce(
                isAlreadyTrusted = false,
                allowBssidRoam = false,
                previousSsid = "YANG",
                currentSsid = "YANG",
            ),
        )
        assertFalse(
            KeepAlivePolicy.shouldTrustBssidForBounce(
                isAlreadyTrusted = false,
                allowBssidRoam = true,
                previousSsid = "",
                currentSsid = "YANG",
            ),
        )
    }

    @Test
    fun enableBroadcastBouncesOnlyWhenForcedOrUnhealthyOrNoConnectedClient() {
        // 原来关闭状态：只需普通开启，不走软重开
        assertFalse(
            KeepAlivePolicy.shouldBounceOnEnableBroadcast(
                wasWirelessEnabled = false,
                forceRefreshExtra = true,
                debuggingManagerActive = false,
                liveTlsPort = 0,
                hasConnectedClient = false,
            ),
        )
        // 已开启且健康且已有设备连接（且未要求 force_refresh）：保持幂等不打断当前连接
        assertFalse(
            KeepAlivePolicy.shouldBounceOnEnableBroadcast(
                wasWirelessEnabled = true,
                forceRefreshExtra = false,
                debuggingManagerActive = true,
                liveTlsPort = 33583,
                hasConnectedClient = true,
            ),
        )
        // 已开启且健康，但反射未能获取已连接设备列表（null）：保守不打断
        assertFalse(
            KeepAlivePolicy.shouldBounceOnEnableBroadcast(
                wasWirelessEnabled = true,
                forceRefreshExtra = false,
                debuggingManagerActive = true,
                liveTlsPort = 33583,
                hasConnectedClient = null,
            ),
        )
        // 已开启且有端口，但实测当前无任何已连接设备（如 NAT/休眠静默断连后 mDNS 老化）：自动软重开刷新
        assertTrue(
            KeepAlivePolicy.shouldBounceOnEnableBroadcast(
                wasWirelessEnabled = true,
                forceRefreshExtra = false,
                debuggingManagerActive = true,
                liveTlsPort = 33583,
                hasConnectedClient = false,
            ),
        )
        // 显式 force_refresh=true（即便已有设备连接）：执行软重开
        assertTrue(
            KeepAlivePolicy.shouldBounceOnEnableBroadcast(
                wasWirelessEnabled = true,
                forceRefreshExtra = true,
                debuggingManagerActive = true,
                liveTlsPort = 33583,
                hasConnectedClient = true,
            ),
        )
        // 状态分裂（debuggingManagerActive=false）：自动软重开自愈
        assertTrue(
            KeepAlivePolicy.shouldBounceOnEnableBroadcast(
                wasWirelessEnabled = true,
                forceRefreshExtra = false,
                debuggingManagerActive = false,
                liveTlsPort = 33583,
                hasConnectedClient = true,
            ),
        )
        // 端口缺失（liveTlsPort=0）：自动软重开刷新
        assertTrue(
            KeepAlivePolicy.shouldBounceOnEnableBroadcast(
                wasWirelessEnabled = true,
                forceRefreshExtra = false,
                debuggingManagerActive = true,
                liveTlsPort = 0,
                hasConnectedClient = true,
            ),
        )
    }

    @Test
    fun toggleBroadcastEvaluatesRealMeasuredState() {
        // 1. 正在 0→350ms→1 软重开窗口中：即便瞬态 Settings=0，仍按原本开启态处理→取消并关闭
        assertEquals(
            KeepAlivePolicy.ToggleBroadcastAction.DISABLE,
            KeepAlivePolicy.evaluateToggleBroadcast(
                wirelessSettingEnabled = false,
                bounceInProgress = true,
                debuggingManagerActive = false,
                liveTlsPort = 0,
            ),
        )
        assertEquals(
            KeepAlivePolicy.ToggleBroadcastAction.DISABLE,
            KeepAlivePolicy.evaluateToggleBroadcast(
                wirelessSettingEnabled = true,
                bounceInProgress = true,
                debuggingManagerActive = true,
                liveTlsPort = 43093,
            ),
        )

        // 2. 明确关闭态：正常开启
        assertEquals(
            KeepAlivePolicy.ToggleBroadcastAction.ENABLE,
            KeepAlivePolicy.evaluateToggleBroadcast(
                wirelessSettingEnabled = false,
                bounceInProgress = false,
                debuggingManagerActive = false,
                liveTlsPort = 0,
            ),
        )

        // 3. 假开启/状态分裂（Settings=1 但 AdbDebuggingManager 未激活）：软重开恢复而非误关
        assertEquals(
            KeepAlivePolicy.ToggleBroadcastAction.RECOVER_BY_BOUNCE,
            KeepAlivePolicy.evaluateToggleBroadcast(
                wirelessSettingEnabled = true,
                bounceInProgress = false,
                debuggingManagerActive = false,
                liveTlsPort = 43093,
            ),
        )

        // 4. 假开启/端口丢失（Settings=1 但无有效 TLS 端口）：软重开恢复而非误关
        assertEquals(
            KeepAlivePolicy.ToggleBroadcastAction.RECOVER_BY_BOUNCE,
            KeepAlivePolicy.evaluateToggleBroadcast(
                wirelessSettingEnabled = true,
                bounceInProgress = false,
                debuggingManagerActive = true,
                liveTlsPort = 0,
            ),
        )
        assertEquals(
            KeepAlivePolicy.ToggleBroadcastAction.RECOVER_BY_BOUNCE,
            KeepAlivePolicy.evaluateToggleBroadcast(
                wirelessSettingEnabled = true,
                bounceInProgress = false,
                debuggingManagerActive = null,
                liveTlsPort = 0,
            ),
        )

        // 5. 健康运行中（Settings=1 且有有效 TLS 端口，且管理器未报告未激活）：正常关闭
        assertEquals(
            KeepAlivePolicy.ToggleBroadcastAction.DISABLE,
            KeepAlivePolicy.evaluateToggleBroadcast(
                wirelessSettingEnabled = true,
                bounceInProgress = false,
                debuggingManagerActive = true,
                liveTlsPort = 43093,
            ),
        )
        assertEquals(
            KeepAlivePolicy.ToggleBroadcastAction.DISABLE,
            KeepAlivePolicy.evaluateToggleBroadcast(
                wirelessSettingEnabled = true,
                bounceInProgress = false,
                debuggingManagerActive = null,
                liveTlsPort = 43093,
            ),
        )
    }
}
