package me.rerere.rikkihub.ui.theme

import android.os.Build
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTonalElevationEnabled
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.hooks.rememberAmoledDarkMode
import me.rerere.rikkihub.ui.hooks.rememberAmoledStrongMode
import me.rerere.rikkihub.ui.hooks.rememberCurrentColorMode
import me.rerere.rikkihub.ui.hooks.rememberUserSettingsState
import me.rerere.rikkihub.utils.getActivity

private val ExtendLightColors = lightExtendColors()
private val ExtendDarkColors = darkExtendColors()
val LocalExtendColors = compositionLocalOf { ExtendLightColors }

// 圆角整体比 M3 默认小一档（对齐 Kelivo）：卡片 12、弹层与对话框 20
private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    largeIncreased = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(20.dp),
    extraLargeIncreased = RoundedCornerShape(20.dp),
    extraExtraLarge = RoundedCornerShape(24.dp),
)

val LocalDarkMode = compositionLocalOf { false }

@Serializable
enum class ColorMode {
    SYSTEM,
    LIGHT,
    DARK
}

@Composable
internal fun rememberInterfaceColors(
    settings: Settings,
    design: InterfaceDesign,
    darkTheme: Boolean,
    amoledDarkMode: Boolean,
    amoledStrong: Boolean,
): ColorScheme {
    val colorScheme = when {
        settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            remember(context, LocalConfiguration.current, darkTheme) {
                if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            }
        }
        else -> remember(settings.themeId, settings.customThemes, darkTheme) {
            val theme = findThemeById(settings.themeId, settings.customThemes)
                ?: findPresetTheme(settings.themeId)
            theme.getColorScheme(dark = darkTheme)
        }
    }
    return remember(design, darkTheme, amoledDarkMode, amoledStrong, colorScheme) {
        val palette = design.palette(colorScheme, darkTheme)
        when {
            amoledStrong -> palette.toAmoledStrong()
            darkTheme && amoledDarkMode -> palette.copy(
                background = AmoledBlack,
                surface = AmoledBlack,
            )
            else -> palette
        }
    }
}

@Composable
fun RikkihubTheme(
    colorMode: ColorMode = rememberCurrentColorMode(),
    content: @Composable () -> Unit
) {
    val settings by rememberUserSettingsState()

    val darkTheme = when (colorMode) {
        ColorMode.SYSTEM -> isSystemInDarkTheme()
        ColorMode.LIGHT -> false
        ColorMode.DARK -> true
    }
    val amoledDarkMode by rememberAmoledDarkMode()
    val amoledStrongMode by rememberAmoledStrongMode()
    val amoledStrong = darkTheme && amoledDarkMode && amoledStrongMode

    val appearance = settings.appearance
    val design = interfaceDesigns.firstOrNull { it.id == appearance.design } ?: interfaceDesigns.first()
    val colorSchemeConverted = rememberInterfaceColors(settings, design, darkTheme, amoledDarkMode, amoledStrong)
    val iconPack = iconPacks.firstOrNull { it.id == appearance.icons }
        ?: iconPacks.first { it.id == design.defaultIcons }
    val finishes = remember(design, colorSchemeConverted, darkTheme, amoledStrong) {
        design.surfaces(colorSchemeConverted, darkTheme, amoledStrong)
    }
    val customIcons = remember(appearance.replacements) { CustomIconCache() }
    val extendColors = if (darkTheme) ExtendDarkColors else ExtendLightColors

    // 更新状态栏图标颜色
    val view = LocalView.current
    val activity = view.context.getActivity()
    // 浮窗用 Application Context 承载，没有可更新系统栏的 Activity。
    if (!view.isInEditMode && activity != null) {
        DisposableEffect(view, activity, darkTheme, LocalConfiguration.current.orientation) {
            val window = activity.window
            val controller = WindowCompat.getInsetsController(window, view)
            val previousLightStatusBars = controller.isAppearanceLightStatusBars
            val previousLightNavigationBars = controller.isAppearanceLightNavigationBars
            controller.apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
            onDispose {
                // 嵌套主题（如终端的深色主题）退出时恢复原有系统栏图标颜色。
                controller.isAppearanceLightStatusBars = previousLightStatusBars
                controller.isAppearanceLightNavigationBars = previousLightNavigationBars
            }
        }
    }

    CompositionLocalProvider(
        LocalDesign provides design,
        LocalAppearance provides appearance,
        LocalIconPack provides iconPack,
        LocalCustomIcons provides customIcons,
        LocalFinishes provides finishes,
        LocalDarkMode provides darkTheme,
        LocalAmoledStrong provides amoledStrong,
        // 强劲模式下按钮等带色调高度的容器也保持纯黑，不叠主色调
        LocalTonalElevationEnabled provides !amoledStrong,
        LocalExtendColors provides extendColors,
        LocalOverscrollFactory provides null,
        // Material 不设默认内容色（回落成黑色）；悬浮窗等没有 Scaffold/Surface 根的界面里，底色带透明度的 Surface
        // 匹配不到对应的内容色，图标就成了黑色，暗色尤其强劲模式下看不见
        LocalContentColor provides colorSchemeConverted.onSurface,
    ) {
        MaterialExpressiveTheme(
            colorScheme = colorSchemeConverted,
            typography = Typography,
            shapes = remember(design) {
                AppShapes.copy(small = RoundedCornerShape(design.corner), medium = RoundedCornerShape(design.corner))
            },
            content = content,
            motionScheme = MotionScheme.expressive()
        )
    }
}

val MaterialTheme.extendColors
    @Composable
    @ReadOnlyComposable
    get() = LocalExtendColors.current
