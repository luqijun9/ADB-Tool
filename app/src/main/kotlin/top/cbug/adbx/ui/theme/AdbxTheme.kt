package top.cbug.adbx.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.github.suqi8.coui.kmp.theme.COUITheme
import io.github.suqi8.coui.kmp.theme.ColorSchemeMode
import io.github.suqi8.coui.kmp.theme.ThemeController

/**
 * 跟随 ColorOS / Realme UI 系统深浅色与莫奈取色的 COUI 主题封装。
 */
@Composable
fun AdbxTheme(
    content: @Composable () -> Unit,
) {
    val controller = remember {
        // darkStyle = null 自动跟随 ColorOS 系统深色样式（增强 / 适中 / 柔和）
        ThemeController(ColorSchemeMode.System, darkStyle = null)
    }
    COUITheme(
        controller = controller,
        content = content,
    )
}
