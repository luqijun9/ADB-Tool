package com.adbtool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.adbtool.core.AdbxConfig
import com.adbtool.core.ClosePolicy
import com.adbtool.core.GuardEvent
import com.adbtool.core.HookStateSnapshot
import com.adbtool.core.PairedAdbDevice
import com.adbtool.data.AdbInspector

class AdbxCodecAndInspectorTest {

    @Test
    fun configRoundTripPreservesFieldsAndNormalizesBounds() {
        val original = AdbxConfig(
            guardEnabled = true,
            closePolicy = ClosePolicy.NEVER_AUTO_CLOSE,
            screenOffDelayMinutes = 9999, // clamped to 1440
            allowBssidRoam = false,
            autoRefreshOnNetworkChange = false,
            allowManualCloseWhenScreenOn = false,
            broadcastControlEnabled = true,
            broadcastToken = "my|token\\test\n",
            fixedTcpPort = 5555,
            autoCopyAddress = true,
        )
        val encoded = original.encode()
        assertFalse("Encoded config must be shell-safe Base64", encoded.contains(" ") || encoded.contains("'"))
        val decoded = AdbxConfig.decode(encoded)
        assertEquals(AdbxConfig.MAX_DELAY_MINUTES, decoded.screenOffDelayMinutes)
        assertEquals(ClosePolicy.NEVER_AUTO_CLOSE, decoded.closePolicy)
        assertFalse(decoded.allowBssidRoam)
        assertFalse(decoded.autoRefreshOnNetworkChange)
        assertFalse(decoded.allowManualCloseWhenScreenOn)
        assertEquals("my|token\\test", decoded.broadcastToken)
        assertEquals(5555, decoded.fixedTcpPort)
        assertTrue(decoded.autoCopyAddress)

        // 旧版配置缺失 autoRefresh 字段时向后兼容，默认为 true
        assertTrue(AdbxConfig.decode(null).autoRefreshOnNetworkChange)
    }

    @Test
    fun hookStateChecksBootIdFreshness() {
        val snap = HookStateSnapshot(
            bootId = "boot-uuid-1",
            updatedAtEpochMs = 123456L,
            apiVersion = 102,
            hookFingerprint = "0123456789abcdef",
            hotReloadCount = 3,
            adbServiceHooked = true,
            wifiReceiverHooked = true,
            settingsProviderHooked = true,
            broadcastReceiverRegistered = true,
            liveTlsPort = 33163,
            screenOffDeadlineEpochMs = 999999L,
            lastPingNonce = "abc123",
        )
        val restored = HookStateSnapshot.decode(snap.encode())
        assertEquals(snap, restored)
        assertEquals(102, restored.apiVersion)
        assertEquals("0123456789abcdef", restored.hookFingerprint)
        assertEquals(3, restored.hotReloadCount)
        assertTrue(restored.isAliveForBoot("boot-uuid-1"))
        assertFalse(restored.isAliveForBoot("boot-uuid-2"))
        assertFalse(restored.isAliveForBoot(""))
    }

    @Test
    fun guardEventListRoundTripAndCapsSize() {
        val events = (1..50).map { i ->
            GuardEvent(
                timestampMs = i * 1000L,
                action = GuardEvent.ACTION_BLOCKED,
                caller = "pkg|$i",
                detail = "line1\nline2\\$i",
                screenOn = i % 2 == 0,
            )
        }
        val decoded = GuardEvent.decodeList(GuardEvent.encodeList(events))
        assertEquals(GuardEvent.MAX_EVENTS, decoded.size)
        assertEquals("pkg|11", decoded.first().caller)
        assertEquals("line1\nline2\\50", decoded.last().detail)
    }

    @Test
    fun pairedDeviceListRoundTripSortsConnectedFirstAndDeduplicates() {
        val raw = listOf(
            PairedAdbDevice(name = "shizuku", fingerprint = "aa:bb:01", connected = false),
            PairedAdbDevice(name = "LP@DESKTOP-HG267JU", fingerprint = "cc:dd:02", connected = true),
            PairedAdbDevice(name = "Wacom|CVE\nTest", fingerprint = "ee:ff:03", connected = false),
            // 重复指纹应自动去重（保留排在前面的连接态条目）
            PairedAdbDevice(name = "LP@DESKTOP-HG267JU", fingerprint = "cc:dd:02", connected = false),
        )
        val encoded = PairedAdbDevice.encodeList(raw)
        assertTrue(encoded.isNotBlank())
        val decoded = PairedAdbDevice.decodeList(encoded)
        assertEquals(3, decoded.size)
        assertEquals("LP@DESKTOP-HG267JU", decoded[0].name)
        assertTrue(decoded[0].connected)
        assertEquals("cc:dd:02", decoded[0].fingerprint)
        assertEquals("shizuku", decoded[1].name)
        assertFalse(decoded[1].connected)
        assertEquals("Wacom|CVE\nTest", decoded[2].name)

        // 空列表编码为空字符串，便于清空 Settings.Global 快照
        assertEquals("", PairedAdbDevice.encodeList(emptyList()))
        assertTrue(PairedAdbDevice.decodeList("").isEmpty())
        assertTrue(PairedAdbDevice.decodeList(null).isEmpty())
    }

    @Test
    fun parseRealRmx3800SsOutputAndResolveDualPorts() {
        val ssOutput = """
            LISTEN      0      4            *:5555                     *:*                   users:(("adbd",pid=28042,fd=15))
            LISTEN      0      4            *:33163                    *:*                   users:(("adbd",pid=28042,fd=24))
            LISTEN      0      128    127.0.0.1:8080                   *:*                   users:(("other",pid=123,fd=4))
        """.trimIndent()
        val ports = AdbInspector.parseAdbdListeningPorts(ssOutput)
        assertEquals(listOf(5555, 33163), ports)

        // 同时开启固定 TCP 5555 与 TLS 无线调试：能准确区分两者
        val dual = AdbInspector.resolveLivePorts(
            tlsEnabled = true,
            hookTlsPort = 0,
            tcpPropPort = 5555,
            adbdListeningPorts = ports,
        )
        assertEquals(5555, dual.tcpPort)
        assertTrue(dual.tcpListeningVerified)
        assertEquals(33163, dual.tlsPort)

        // 当 TLS 开关关闭时，绝不误报旧的 TLS 端口，但仍正确显示经实测监听的固定 TCP 端口
        val tcpOnly = AdbInspector.resolveLivePorts(
            tlsEnabled = false,
            hookTlsPort = 33163,
            tcpPropPort = 5555,
            adbdListeningPorts = listOf(5555),
            hasSocketTruth = true,
        )
        assertNull(tcpOnly.tlsPort)
        assertEquals(5555, tcpOnly.tcpPort)
        assertTrue(tcpOnly.tcpListeningVerified)

        // 无 Root（hasSocketTruth=false）时，即使 service.adb.tcp.port 残留 5555，也绝不虚报为固定 TCP 运行中
        val noRootStaleProp = AdbInspector.resolveLivePorts(
            tlsEnabled = true,
            hookTlsPort = 34567,
            tcpPropPort = 5555,
            adbdListeningPorts = emptyList(),
            hasSocketTruth = false,
        )
        assertNull(noRootStaleProp.tcpPort)
        assertFalse(noRootStaleProp.tcpListeningVerified)
        assertEquals(5555, noRootStaleProp.tcpPropPort)
        assertEquals(34567, noRootStaleProp.tlsPort)

        // 有 Root 且 ss 实测 adbd 未监听 5555：即使 prop 为 5555 也不虚报
        val stalePropWithRoot = AdbInspector.resolveLivePorts(
            tlsEnabled = false,
            hookTlsPort = 0,
            tcpPropPort = 5555,
            adbdListeningPorts = emptyList(),
            hasSocketTruth = true,
        )
        assertNull(stalePropWithRoot.tcpPort)
        assertFalse(stalePropWithRoot.tcpListeningVerified)
    }
}
