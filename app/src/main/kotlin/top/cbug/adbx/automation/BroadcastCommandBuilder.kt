package top.cbug.adbx.automation

import top.cbug.adbx.core.AdbxConfig
import top.cbug.adbx.core.AdbxContract

/**
 * 自动化广播对应的本机 Shell 命令构建器（不含 `adb shell` 前缀）。
 *
 * 适用于 MacroDroid「Shell 脚本（Root / Shizuku）」、Tasker「Run Shell」、Termux 等直接执行场景：
 * - 常规 5 个无线调试与锁屏策略广播由 `system_server` 动态注册（`RECEIVER_EXPORTED`），
 *   无需指定 `-p android`，直接 `am broadcast -a <action>` 即可在 ADB Tool 强停/冻结时秒级送达；
 * - 固定 TCP 端口 2 个广播由 `AndroidManifest.xml` 静态注册的 [AdbControlReceiver] 处理，
 *   因此必须附带 `-p top.cbug.adbx --include-stopped-packages`，确保 Android 8+ 隐式限制下与强停后仍能拉起。
 */
object BroadcastCommandBuilder {

    private val SAFE_SHELL_TOKEN = Regex("^[A-Za-z0-9._:/@-]+$")

    fun buildShellCommand(
        action: String,
        config: AdbxConfig,
    ): String {
        val parts = mutableListOf("am", "broadcast", "-a", action)

        when (action) {
            AdbxContract.ACTION_SET_WIRELESS_ADB -> {
                parts += listOf("--ez", AdbxContract.EXTRA_ENABLED, "true")
            }
            AdbxContract.ACTION_SET_KEEP_ALIVE -> {
                parts += listOf(
                    "--ez",
                    AdbxContract.EXTRA_ENABLED,
                    "true",
                    "--ei",
                    AdbxContract.EXTRA_DELAY_MINUTES,
                    "30",
                )
            }
            AdbxContract.ACTION_ENABLE_FIXED_TCP -> {
                parts += listOf(
                    "-p",
                    AdbxContract.PACKAGE_NAME,
                    "--include-stopped-packages",
                    "--ei",
                    AdbxContract.EXTRA_PORT,
                    config.fixedTcpPort.toString(),
                )
            }
            AdbxContract.ACTION_DISABLE_FIXED_TCP -> {
                parts += listOf(
                    "-p",
                    AdbxContract.PACKAGE_NAME,
                    "--include-stopped-packages",
                )
            }
        }

        val token = config.broadcastToken.trim()
        if (token.isNotEmpty()) {
            parts += listOf("--es", AdbxContract.EXTRA_TOKEN, shellQuote(token))
        }

        return parts.joinToString(" ")
    }

    internal fun shellQuote(value: String): String {
        if (SAFE_SHELL_TOKEN.matches(value)) return value
        return "'" + value.replace("'", "'\\''") + "'"
    }
}
