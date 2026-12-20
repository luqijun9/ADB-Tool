package top.cbug.adbx.xposed

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import top.cbug.adbx.core.AdbxContract

/**
 * ADB_X v2 LSPosed 入口。
 *
 * 作用域只需勾选「系统框架 (android)」。
 * 在 system_server 进程内，系统会先后加载 `android`（核心框架，含 AdbService / AdbDebuggingManager）
 * 与 `com.android.providers.settings`（SettingsProvider，拦截全局所有写入 adb_wifi_enabled 的调用）。
 */
class XposedEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        when (lpparam.packageName) {
            "android" -> {
                log("Injected into system_server (package=android, process=${lpparam.processName})")
                SystemServerGuard.installAndroidHooks(lpparam)
                // 部分 ROM/框架下 SettingsProvider 也可能与 android 共享或早先可见，顺手探测安装
                SystemServerGuard.tryInstallSettingsProviderHooks(lpparam.classLoader)
            }
            "com.android.providers.settings" -> {
                log("Injected into SettingsProvider (process=${lpparam.processName})")
                SystemServerGuard.tryInstallSettingsProviderHooks(lpparam.classLoader)
            }
        }
    }

    companion object {
        fun log(msg: String) {
            XposedBridge.log("[${AdbxContract.TAG}] $msg")
        }

        fun log(msg: String, t: Throwable) {
            XposedBridge.log("[${AdbxContract.TAG}] $msg: ${t.javaClass.simpleName}: ${t.message}")
            XposedBridge.log(t)
        }
    }
}
