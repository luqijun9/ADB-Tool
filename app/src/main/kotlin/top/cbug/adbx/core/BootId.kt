package top.cbug.adbx.core

import java.io.File

/**
 * 读取 Linux 内核本次启动唯一标识（/proc/sys/kernel/random/boot_id）。
 *
 * 该文件对所有进程全局可读（0444），每次重启都会重新生成随机 UUID。
 * App 与 system_server Hook 均读取同一 bootId，用来准确判定 Hook 状态是否属于当前开机周期，
 * 避免重启后误把 Settings.Global 中残存的旧状态当成 Hook 存活。
 */
object BootId {
    @Volatile
    private var cached: String? = null

    fun current(): String {
        cached?.let { return it }
        val id = runCatching {
            File("/proc/sys/kernel/random/boot_id").readText().trim()
        }.getOrDefault("")
        if (id.isNotEmpty()) {
            cached = id
        }
        return id
    }
}
