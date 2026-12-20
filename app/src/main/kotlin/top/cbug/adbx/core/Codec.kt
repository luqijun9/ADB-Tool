package top.cbug.adbx.core

import java.util.Base64

/**
 * 纯 Kotlin 轻量编解码工具（零外部依赖，兼容 JVM 单测与 Android API 30+）。
 *
 * 选用 Base64 URL-safe（不含 + / = 空格 换行 引号）对 Settings.Global 字符串进行包装，
 * 避免通过 `su -c "settings put global ..."` 写入时发生 Shell 转义或截断问题。
 */
object Codec {
    fun encodeBase64Url(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    fun decodeBase64Url(encoded: String): String? = try {
        val cleaned = encoded.trim()
        if (cleaned.isEmpty()) null
        else String(Base64.getUrlDecoder().decode(cleaned), Charsets.UTF_8)
    } catch (_: Throwable) {
        null
    }

    fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace("\r", "")
        .replace("|", "\\p")

    fun unescape(value: String): String {
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    '\\' -> sb.append('\\')
                    'n' -> sb.append('\n')
                    'p' -> sb.append('|')
                    else -> sb.append(value[i + 1])
                }
                i += 2
            } else {
                sb.append(ch)
                i += 1
            }
        }
        return sb.toString()
    }

    fun parseKeyValues(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (line in text.lineSequence()) {
            val idx = line.indexOf('=')
            if (idx > 0) {
                out[line.substring(0, idx).trim()] = line.substring(idx + 1)
            }
        }
        return out
    }
}
