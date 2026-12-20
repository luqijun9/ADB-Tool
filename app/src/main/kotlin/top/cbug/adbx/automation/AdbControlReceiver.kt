package top.cbug.adbx.automation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import top.cbug.adbx.core.AdbxConfig
import top.cbug.adbx.core.AdbxContract
import top.cbug.adbx.core.ClosePolicy
import top.cbug.adbx.core.KeepAlivePolicy
import top.cbug.adbx.data.AdbRepository

/**
 * 外部自动化广播接收器（MacroDroid / Tasker / Automate / `adb shell am broadcast`）。
 *
 * 与 system_server Hook 的防重协同设计：
 * ① 解决场景：
 *    - 当 LSPosed system_server Hook 正常运行且 `broadcastReceiverRegistered = true` 时，
 *      常规 TLS 开关与保活策略广播（ENABLE/DISABLE/TOGGLE/SET_WIRELESS_ADB/SET_KEEP_ALIVE）
 *      已经由 system_server 原生接收器在 <1ms 内直接完成，不受 ColorOS 后台冻结影响；
 *      本 Receiver 检测到 Hook 存活时主动跳过上述动作，防止双执行（尤其防止 TOGGLE 翻转两次）。
 *    - 固定 TCP 端口动作（ENABLE_FIXED_TCP / DISABLE_FIXED_TCP）需要 `resetprop` + 重启 `adbd`，
 *      system_server 受 SELinux 限制不便执行，因此始终由本 Receiver 在后台协程通过 Root 执行。
 *    - 若未激活 LSPosed（纯 Root 降级模式），则本 Receiver 接管全部 7 类自动化广播。
 * ② 线程安全：
 *    - 严格使用 goAsync() + Dispatchers.IO 协程，绝不在主线程阻塞执行 su。
 */
class AdbControlReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val pending = goAsync()
        val appCtx = context.applicationContext

        receiverScope.launch {
            try {
                handleIntent(appCtx, intent, action)
            } catch (t: Throwable) {
                Log.w(AdbxContract.TAG, "AdbControlReceiver failed for $action", t)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun handleIntent(ctx: Context, intent: Intent, action: String) {
        val cfg = AdbRepository.loadConfig(ctx)
        val source = intent.getStringExtra(AdbxContract.EXTRA_SOURCE).orEmpty()
        val token = intent.getStringExtra(AdbxContract.EXTRA_TOKEN)
        val isInternalSource = source == "adbx_ui" || source == "adbx_tile"

        if (!isInternalSource && !KeepAlivePolicy.verifyBroadcastAccess(cfg, token)) {
            Log.w(AdbxContract.TAG, "Broadcast denied: $action (disabled or invalid token)")
            return
        }

        val hookSnap = AdbRepository.readHookState(ctx)
        val hookHandlesBroadcasts = AdbRepository.isHookAliveNow(ctx) && hookSnap.broadcastReceiverRegistered

        when (action) {
            AdbxContract.ACTION_ENABLE_FIXED_TCP -> {
                val port = parsePortExtra(intent) ?: cfg.fixedTcpPort
                val ok = AdbRepository.enableFixedTcpPort(port)
                Log.i(AdbxContract.TAG, "Broadcast ENABLE_FIXED_TCP($port) -> $ok")
            }
            AdbxContract.ACTION_DISABLE_FIXED_TCP -> {
                val ok = AdbRepository.disableFixedTcpPort(cfg.fixedTcpPort)
                Log.i(AdbxContract.TAG, "Broadcast DISABLE_FIXED_TCP -> $ok")
            }
            AdbxContract.ACTION_ENABLE_WIRELESS_ADB -> {
                if (hookHandlesBroadcasts) return
                applyOptionalDelay(ctx, cfg, intent)
                AdbRepository.setWirelessAdb(ctx, enabled = true, source = "broadcast_fallback")
                val mode = intent.getStringExtra(AdbxContract.EXTRA_MODE)
                if (mode.equals("tcp", ignoreCase = true)) {
                    val port = parsePortExtra(intent) ?: cfg.fixedTcpPort
                    AdbRepository.enableFixedTcpPort(port)
                }
            }
            AdbxContract.ACTION_DISABLE_WIRELESS_ADB -> {
                if (hookHandlesBroadcasts) return
                AdbRepository.setWirelessAdb(ctx, enabled = false, source = "broadcast_fallback")
            }
            AdbxContract.ACTION_TOGGLE_WIRELESS_ADB -> {
                if (hookHandlesBroadcasts) return
                val target = !AdbRepository.isWirelessAdbEnabled(ctx)
                AdbRepository.setWirelessAdb(ctx, enabled = target, source = "broadcast_fallback")
            }
            AdbxContract.ACTION_SET_WIRELESS_ADB -> {
                if (hookHandlesBroadcasts) return
                @Suppress("DEPRECATION")
                val target = KeepAlivePolicy.parseFlexibleBoolean(intent.extras?.get(AdbxContract.EXTRA_ENABLED))
                    ?: return
                if (target) applyOptionalDelay(ctx, cfg, intent)
                AdbRepository.setWirelessAdb(ctx, enabled = target, source = "broadcast_fallback")
            }
            AdbxContract.ACTION_SET_KEEP_ALIVE -> {
                if (hookHandlesBroadcasts) return
                @Suppress("DEPRECATION")
                val enabled = KeepAlivePolicy.parseFlexibleBoolean(intent.extras?.get(AdbxContract.EXTRA_ENABLED))
                val delayMinutes = parseDelayExtra(intent)
                var next = cfg
                if (enabled != null) next = next.copy(guardEnabled = enabled)
                if (delayMinutes != null) {
                    next = if (delayMinutes <= 0) {
                        next.copy(closePolicy = ClosePolicy.NEVER_AUTO_CLOSE)
                    } else {
                        next.copy(
                            closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF,
                            screenOffDelayMinutes = delayMinutes,
                        )
                    }
                }
                AdbRepository.saveConfig(ctx, next)
            }
        }
    }

    private suspend fun applyOptionalDelay(ctx: Context, cfg: AdbxConfig, intent: Intent) {
        val delayMinutes = parseDelayExtra(intent) ?: return
        val next = if (delayMinutes <= 0) {
            cfg.copy(guardEnabled = true, closePolicy = ClosePolicy.NEVER_AUTO_CLOSE)
        } else {
            cfg.copy(
                guardEnabled = true,
                closePolicy = ClosePolicy.DELAY_AFTER_SCREEN_OFF,
                screenOffDelayMinutes = delayMinutes,
            )
        }
        AdbRepository.saveConfig(ctx, next)
    }

    private fun parsePortExtra(intent: Intent): Int? {
        @Suppress("DEPRECATION")
        val raw = intent.extras?.get(AdbxContract.EXTRA_PORT) ?: return null
        val p = when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
        return p?.takeIf { it in AdbxConfig.MIN_PORT..AdbxConfig.MAX_PORT }
    }

    private fun parseDelayExtra(intent: Intent): Int? {
        @Suppress("DEPRECATION")
        val raw = intent.extras?.get(AdbxContract.EXTRA_DELAY_MINUTES) ?: return null
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    }
}
