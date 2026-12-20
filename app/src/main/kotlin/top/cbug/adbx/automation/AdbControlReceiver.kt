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
import top.cbug.adbx.core.KeepAlivePolicy
import top.cbug.adbx.data.AdbRepository

/**
 * 固定 TCP 端口专用广播接收器（MacroDroid / Tasker 显式发给包名 `top.cbug.adbx`）。
 *
 * ① 为什么只有固定 TCP 端口放在 App 侧接收：
 *    Android 15 SELinux `plat_sepolicy.cil` 对 `adbd_config_prop`（`service.adb.tcp.port`）
 *    仅放行 `adbd` 与 `vendor_init`，并对 `system_server` 设有 `neverallow`，
 *    所以修改固定 TCP 端口必须通过 Root (`resetprop`/`setprop` + 重启 `adbd`) 完成。
 * ② 常规开关无线调试与调整锁屏延迟策略完全不需要本 Receiver，直接发给包名 `android`
 *    由 system_server 内的 API 102 模块零后台、零 Root 执行。
 * ③ 线程安全：严格使用 goAsync() + Dispatchers.IO 协程，绝不在主线程阻塞执行 su。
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
        val token = intent.getStringExtra(AdbxContract.EXTRA_TOKEN)
        if (!KeepAlivePolicy.verifyBroadcastAccess(cfg, token)) {
            Log.w(AdbxContract.TAG, "Fixed-TCP broadcast denied: $action (disabled or invalid token)")
            return
        }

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
        }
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

    companion object {
        private val receiverScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    }
}
