package top.cbug.adbx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import top.cbug.adbx.automation.BroadcastCommandBuilder
import top.cbug.adbx.core.AdbxConfig
import top.cbug.adbx.core.AdbxContract

class BroadcastCommandBuilderTest {

    @Test
    fun regularWirelessActionsOmitAdbShellPrefixAndAndroidPackage() {
        val cfg = AdbxConfig(broadcastToken = "", fixedTcpPort = 5555)

        val enable = BroadcastCommandBuilder.buildShellCommand(AdbxContract.ACTION_ENABLE_WIRELESS_ADB, cfg)
        assertEquals("am broadcast -a ${AdbxContract.ACTION_ENABLE_WIRELESS_ADB}", enable)
        assertFalse(enable.startsWith("adb shell"))

        val disable = BroadcastCommandBuilder.buildShellCommand(AdbxContract.ACTION_DISABLE_WIRELESS_ADB, cfg)
        assertEquals("am broadcast -a ${AdbxContract.ACTION_DISABLE_WIRELESS_ADB}", disable)

        val toggle = BroadcastCommandBuilder.buildShellCommand(AdbxContract.ACTION_TOGGLE_WIRELESS_ADB, cfg)
        assertEquals("am broadcast -a ${AdbxContract.ACTION_TOGGLE_WIRELESS_ADB}", toggle)

        val set = BroadcastCommandBuilder.buildShellCommand(AdbxContract.ACTION_SET_WIRELESS_ADB, cfg)
        assertEquals("am broadcast -a ${AdbxContract.ACTION_SET_WIRELESS_ADB} --ez enabled true", set)

        val keepAlive = BroadcastCommandBuilder.buildShellCommand(AdbxContract.ACTION_SET_KEEP_ALIVE, cfg)
        assertEquals(
            "am broadcast -a ${AdbxContract.ACTION_SET_KEEP_ALIVE} --ez enabled true --ei delay_minutes 30",
            keepAlive,
        )
    }

    @Test
    fun fixedTcpActionsIncludeExplicitPackageStoppedFlagAndConfiguredPort() {
        val cfg = AdbxConfig(broadcastToken = "", fixedTcpPort = 5566)

        val enableTcp = BroadcastCommandBuilder.buildShellCommand(AdbxContract.ACTION_ENABLE_FIXED_TCP, cfg)
        assertEquals(
            "am broadcast -a ${AdbxContract.ACTION_ENABLE_FIXED_TCP} -p ${AdbxContract.PACKAGE_NAME} --include-stopped-packages --ei port 5566",
            enableTcp,
        )

        val disableTcp = BroadcastCommandBuilder.buildShellCommand(AdbxContract.ACTION_DISABLE_FIXED_TCP, cfg)
        assertEquals(
            "am broadcast -a ${AdbxContract.ACTION_DISABLE_FIXED_TCP} -p ${AdbxContract.PACKAGE_NAME} --include-stopped-packages",
            disableTcp,
        )
    }

    @Test
    fun tokenIsAppendedAndShellQuotedSafely() {
        val plainCfg = AdbxConfig(broadcastToken = "sec_123-ok")
        assertEquals(
            "am broadcast -a ${AdbxContract.ACTION_ENABLE_WIRELESS_ADB} --es token sec_123-ok",
            BroadcastCommandBuilder.buildShellCommand(AdbxContract.ACTION_ENABLE_WIRELESS_ADB, plainCfg),
        )

        val specialCfg = AdbxConfig(broadcastToken = "a b'c\$d")
        assertEquals(
            "am broadcast -a ${AdbxContract.ACTION_DISABLE_WIRELESS_ADB} --es token 'a b'\\''c\$d'",
            BroadcastCommandBuilder.buildShellCommand(AdbxContract.ACTION_DISABLE_WIRELESS_ADB, specialCfg),
        )
    }
}
