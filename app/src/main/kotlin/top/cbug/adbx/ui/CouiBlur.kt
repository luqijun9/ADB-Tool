package top.cbug.adbx.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import io.github.suqi8.coui.kmp.basic.ScrollBehavior
import io.github.suqi8.coui.kmp.blur.Backdrop
import io.github.suqi8.coui.kmp.blur.LayerBackdrop
import io.github.suqi8.coui.kmp.blur.MaterialBlendMode
import io.github.suqi8.coui.kmp.blur.MaterialBlurStyle
import io.github.suqi8.coui.kmp.blur.ViewBlurStyle
import io.github.suqi8.coui.kmp.blur.couiMaterialBlur
import io.github.suqi8.coui.kmp.blur.couiViewBlur
import io.github.suqi8.coui.kmp.blur.rememberLayerBackdrop
import io.github.suqi8.coui.kmp.effect.MaterialBackdropProvider
import io.github.suqi8.coui.kmp.effect.MaterialBackdropSpec
import io.github.suqi8.coui.kmp.effect.MaterialBlurBlendMode
import io.github.suqi8.coui.kmp.effect.MaterialBlurProvider
import io.github.suqi8.coui.kmp.effect.MaterialBlurSpec
import io.github.suqi8.coui.kmp.shader.isRuntimeShaderSupported
import io.github.suqi8.coui.kmp.theme.COUITheme
import io.github.suqi8.coui.kmp.utils.overScrollVertical
import io.github.suqi8.coui.kmp.utils.scrollEndHaptic

/**
 * 创建页面级离屏背景录制层，供顶栏凝光（TopAppBarGlow）、底部悬浮胶囊（LocalMaterialBackdrop）
 * 以及弹窗/下拉菜单（LocalPopupMaterialBlur / LocalPanelMaterialBlur）采样。
 *
 * ① 解决的真实场景与版本边界：本工程 minSdk=30，而 coui-blur 的 RuntimeShader 毛玻璃仅在
 *    Android 13 (API 33+) 可用。
 * ② 防御边界：仅在 isRuntimeShaderSupported() 为 true 时才创建 LayerBackdrop（采用默认单次录制
 *    onDraw + backgroundColor 铺底，避免每帧双倍绘制并防止透明边缘出现色块）；
 *    API 30~32 直接返回 null，所有消费者自动走 COUI 内置实色兜底，不产生任何无效离屏录制开销。
 */
@Composable
fun rememberPageBackdrop(): LayerBackdrop? {
    if (!isRuntimeShaderSupported()) return null
    val background = COUITheme.colorScheme.backgroundWithCard
    return rememberLayerBackdrop(backgroundColor = background)
}

/**
 * 将 [Backdrop] 桥接至 `coui-ui` 的 `LocalMaterialBackdrop`（悬浮底栏、按钮、FAB、工具栏等）。
 * 注意：被采样的录制层绝不能包含采样组件自身，否则会形成帧间自采样反馈环。
 */
@Composable
fun rememberMaterialBackdropProvider(backdrop: Backdrop?): MaterialBackdropProvider? {
    val shaderSupported = isRuntimeShaderSupported()
    return remember(backdrop, shaderSupported) {
        if (shaderSupported && backdrop != null) {
            object : MaterialBackdropProvider {
                override fun materialBackdrop(spec: MaterialBackdropSpec, shape: Shape): Modifier =
                    Modifier.couiViewBlur(
                        backdrop = backdrop,
                        style = spec.toViewBlurStyle(),
                        shape = shape,
                    )

                override fun animatedMaterialBackdrop(
                    spec: () -> MaterialBackdropSpec,
                    shape: Shape,
                ): Modifier = Modifier.couiViewBlur(
                    backdrop = backdrop,
                    style = { spec().toViewBlurStyle() },
                    shape = shape,
                )
            }
        } else {
            null
        }
    }
}

/**
 * 将 [Backdrop] 桥接至 `coui-ui` 的 `LocalPopupMaterialBlur`（下拉菜单、弹出列表）
 * 与 `LocalPanelMaterialBlur`（OverlayDialog / OverlayBottomSheet 等全部浮层面板）。
 * 在不支持 RuntimeShader 的设备上返回 null，自动回退为 COUI 实色面板。
 */
@Composable
fun rememberPopupMaterialBlur(backdrop: Backdrop?): MaterialBlurProvider? {
    val shaderSupported = isRuntimeShaderSupported()
    return remember(backdrop, shaderSupported) {
        if (shaderSupported && backdrop != null) {
            MaterialBlurProvider { spec, shape ->
                Modifier.couiMaterialBlur(
                    backdrop = backdrop,
                    style = spec.toMaterialBlurStyle(),
                    shape = shape,
                )
            }
        } else {
            null
        }
    }
}

/**
 * 惰性读取 Scaffold [PaddingValues]：在布局测量阶段而非组合阶段读取动态顶栏/底栏高度，
 * 避免折叠顶栏滚动时列表落后一帧，同时补齐 COUI 标准的 12dp 顶部留白与系统导航栏底边距兜底。
 */
@Stable
class PageContentPadding(
    private val innerPadding: PaddingValues,
    private val navBottom: Dp,
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp =
        innerPadding.calculateLeftPadding(layoutDirection)

    override fun calculateTopPadding(): Dp = innerPadding.calculateTopPadding() + 12.dp

    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp =
        innerPadding.calculateRightPadding(layoutDirection)

    override fun calculateBottomPadding(): Dp = max(innerPadding.calculateBottomPadding(), navBottom)
}

/**
 * COUI 17 标准页面列表滚动修饰符组合：边界触觉反馈 + COUI 垂直弹性过滚 + 顶栏折叠联动。
 */
fun Modifier.couiListScroll(scrollBehavior: ScrollBehavior): Modifier = this
    .fillMaxSize()
    .scrollEndHaptic()
    .overScrollVertical()
    .nestedScroll(scrollBehavior.nestedScrollConnection)

private fun MaterialBackdropSpec.toViewBlurStyle(): ViewBlurStyle = ViewBlurStyle(
    blurRadiusPx = blurRadiusPx,
    layer1 = layer1,
    mode1 = mode1,
    layer2 = layer2,
    mode2 = mode2,
)

private fun MaterialBlurSpec.toMaterialBlurStyle(): MaterialBlurStyle = MaterialBlurStyle(
    blurRadiusPx = blurRadiusPx,
    mixColor = mixColor,
    blendColor = blendColor,
    blendMode = when (blendMode) {
        MaterialBlurBlendMode.Overlay -> MaterialBlendMode.Overlay
        MaterialBlurBlendMode.ColorDodge -> MaterialBlendMode.ColorDodge
        MaterialBlurBlendMode.GlowOverlay -> MaterialBlendMode.GlowOverlay
        MaterialBlurBlendMode.GlowColorDodge -> MaterialBlendMode.GlowColorDodge
    },
)
