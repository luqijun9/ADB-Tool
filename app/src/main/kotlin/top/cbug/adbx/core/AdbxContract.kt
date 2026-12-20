package top.cbug.adbx.core

/**
 * ADB_X v2 统一跨进程契约（App ↔ system_server Hook ↔ MacroDroid/Tasker 广播接口）。
 *
 * 所有配置、Hook 运行状态与拦截事件均通过单一权威通道（Settings.Global + 内部广播）同步，
 * 彻底消除 v1 中多通道状态分裂、文件权限/SELinux 静默失败等问题。
 */
object AdbxContract {
    const val PACKAGE_NAME = "top.cbug.adbx"
    const val TAG = "ADB_X_V2"

    // ---------------- Settings.Global 统一 IPC 键 ----------------
    /** 持久化用户配置（Base64 URL-safe 编码的键值对，原生跨重启持久化） */
    const val GLOBAL_KEY_CONFIG = "adbx_v2_config"

    /** system_server Hook 实时状态快照（含 bootId、各 Hook 命中位、真实 TLS 端口、锁屏截止时间） */
    const val GLOBAL_KEY_HOOK_STATE = "adbx_v2_hook_state"

    /** system_server Hook 写入的最近拦截/自动化事件环形日志 */
    const val GLOBAL_KEY_EVENTS = "adbx_v2_events"

    // ---------------- 对外开放的自动化广播（MacroDroid / Tasker / adb am broadcast） ----------------
    /** 开启无线调试。可选 extra: mode("tls"|"tcp"), port(Int), delay_minutes(Int), token(String) */
    const val ACTION_ENABLE_WIRELESS_ADB = "top.cbug.adbx.action.ENABLE_WIRELESS_ADB"

    /** 关闭无线调试（始终放行，不受防关闭拦截）。可选 extra: token(String) */
    const val ACTION_DISABLE_WIRELESS_ADB = "top.cbug.adbx.action.DISABLE_WIRELESS_ADB"

    /** 切换无线调试状态。可选 extra: token(String) */
    const val ACTION_TOGGLE_WIRELESS_ADB = "top.cbug.adbx.action.TOGGLE_WIRELESS_ADB"

    /** 统一控制开关。必填 extra: enabled(Boolean/Int/String)；可选 delay_minutes, port, token */
    const val ACTION_SET_WIRELESS_ADB = "top.cbug.adbx.action.SET_WIRELESS_ADB"

    /** 动态调整锁屏防关闭/延迟关闭策略。extra: enabled(Boolean), delay_minutes(Int, <=0 表示永不自动关闭), token */
    const val ACTION_SET_KEEP_ALIVE = "top.cbug.adbx.action.SET_KEEP_ALIVE"

    /** 开启固定 TCP 端口模式（等价 adb tcpip <port>）。可选 extra: port(Int, 默认配置端口), token */
    const val ACTION_ENABLE_FIXED_TCP = "top.cbug.adbx.action.ENABLE_FIXED_TCP"

    /** 关闭固定 TCP 端口模式并切回 TLS 无线调试。可选 extra: token */
    const val ACTION_DISABLE_FIXED_TCP = "top.cbug.adbx.action.DISABLE_FIXED_TCP"

    // ---------------- 内部控制广播（App ↔ system_server Hook） ----------------
    const val ACTION_INTERNAL_PING = "top.cbug.adbx.internal.PING"
    const val ACTION_INTERNAL_CLEAR_LOGS = "top.cbug.adbx.internal.CLEAR_LOGS"
    const val ACTION_INTERNAL_RELOAD_CONFIG = "top.cbug.adbx.internal.RELOAD_CONFIG"
    const val ACTION_INTERNAL_DELAYED_CLOSE_ALARM = "top.cbug.adbx.internal.DELAYED_CLOSE_ALARM"

    // ---------------- 广播 Extra 键名 ----------------
    const val EXTRA_ENABLED = "enabled"
    const val EXTRA_DELAY_MINUTES = "delay_minutes"
    const val EXTRA_PORT = "port"
    const val EXTRA_MODE = "mode"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_NONCE = "nonce"
    const val EXTRA_SOURCE = "source"
}
