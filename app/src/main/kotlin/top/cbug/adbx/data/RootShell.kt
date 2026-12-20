package top.cbug.adbx.data

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 简洁、无误判的 Root / Shell 命令执行器。
 *
 * 修复了旧版 ShellUtils 的关键缺陷：
 * 1. 探测 Root 必须严格验证 `exitCode == 0 && output.contains("uid=0")`，
 *    彻底杜绝 `which su` 空返回被误判为已 Root；
 * 2. 读取子进程输出使用后台 reader 线程，避免输出超过 64KB 管道缓冲区时 waitFor() 死锁；
 * 3. 对外暴露 suspend API 并强制切到 Dispatchers.IO，杜绝主线程卡顿。
 */
object RootShell {

    data class CmdResult(
        val exitCode: Int,
        val output: String,
    ) {
        val isSuccess: Boolean get() = exitCode == 0
    }

    private const val CACHE_TTL_MS = 30_000L

    private val SU_CANDIDATES = listOf(
        listOf("/system/bin/su", "-c"),
        listOf("su", "-c"),
        listOf("/data/adb/ksu/bin/su", "-c"),
        listOf("/data/adb/magisk/su", "-c"),
    )

    @Volatile private var cachedSuPrefix: List<String>? = null
    @Volatile private var cachedHasRoot: Boolean = false
    @Volatile private var lastProbeMs: Long = 0L

    suspend fun hasRoot(forceRefresh: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        hasRootBlocking(forceRefresh)
    }

    fun hasRootBlocking(forceRefresh: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (!forceRefresh && lastProbeMs > 0L && (now - lastProbeMs) < CACHE_TTL_MS) {
            return cachedHasRoot
        }
        val candidates = buildList {
            cachedSuPrefix?.let { add(it) }
            SU_CANDIDATES.forEach { if (it != cachedSuPrefix) add(it) }
        }
        for (prefix in candidates) {
            val res = runProcess(prefix + "id", timeoutMs = 2_500L)
            if (res.isSuccess && res.output.contains("uid=0")) {
                cachedSuPrefix = prefix
                cachedHasRoot = true
                lastProbeMs = now
                return true
            }
        }
        cachedSuPrefix = null
        cachedHasRoot = false
        lastProbeMs = now
        return false
    }

    suspend fun execSu(command: String, timeoutMs: Long = 4_000L): CmdResult =
        withContext(Dispatchers.IO) { execSuBlocking(command, timeoutMs) }

    fun execSuBlocking(command: String, timeoutMs: Long = 4_000L): CmdResult {
        val prefix = cachedSuPrefix ?: run {
            if (!hasRootBlocking(forceRefresh = false)) {
                return CmdResult(-1, "root unavailable")
            }
            cachedSuPrefix ?: return CmdResult(-1, "root unavailable")
        }
        val res = runProcess(prefix + command, timeoutMs)
        // 若缓存的 su 路径异常失效，刷新一次探测并重试
        if (res.exitCode == 127 || res.output.contains("su not found", ignoreCase = true)) {
            if (hasRootBlocking(forceRefresh = true)) {
                val refreshed = cachedSuPrefix ?: return res
                return runProcess(refreshed + command, timeoutMs)
            }
        }
        return res
    }

    suspend fun execSh(command: String, timeoutMs: Long = 2_500L): CmdResult =
        withContext(Dispatchers.IO) { runProcess(listOf("/system/bin/sh", "-c", command), timeoutMs) }

    private fun runProcess(cmd: List<String>, timeoutMs: Long): CmdResult {
        return try {
            val proc = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            val outBuffer = StringBuilder()
            val reader = Thread {
                runCatching {
                    proc.inputStream.bufferedReader().use { br ->
                        val chunk = CharArray(4096)
                        while (true) {
                            val n = br.read(chunk)
                            if (n < 0) break
                            outBuffer.append(chunk, 0, n)
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                reader.join(300)
                return CmdResult(-2, "timeout")
            }
            reader.join(500)
            CmdResult(proc.exitValue(), outBuffer.toString())
        } catch (t: Throwable) {
            CmdResult(-1, t.message ?: t.javaClass.simpleName)
        }
    }
}
