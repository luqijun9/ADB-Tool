package top.cbug.adbx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.cbug.adbx.core.AdbxConfig
import top.cbug.adbx.core.ClosePolicy
import top.cbug.adbx.core.KeepAlivePolicy
import top.cbug.adbx.core.KeepAlivePolicy.DisableDecision
import top.cbug.adbx.core.KeepAlivePolicy.DisableRequest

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
}
