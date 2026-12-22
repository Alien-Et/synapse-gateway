package io.synapse.app.ui.theme

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import java.util.Locale

/** 明暗模式：跟随系统 / 强制深色 / 强制浅色。 */
enum class ThemeMode { Light, Dark, System }

/**
 * 供应商列表图标的底框样式（外观主题页里可选，默认白色圆角底框）。
 *
 * - [White]：白色圆角方块托底，彩色图标原色显示，深/浅色主题都清楚；
 * - [Gradient]：原来的主题渐变底框（primaryContainer → secondaryContainer）；
 * - [None]：无底框，图标直接放在列表里。
 *
 * 渐变 / 无底框时，单色图标（ChatGPT / Cline）由列表页按主题染成前景色（深色主题反白），
 * 否则黑色图标会和暗底糊在一起；白色底框下保持原色。
 */
enum class ProviderIconStyle(val key: String, val label: String) {
    White("white", "白色圆角底框"),
    Gradient("gradient", "渐变底框"),
    None("none", "无底框"),
    ;

    companion object {
        fun fromKey(key: String?): ProviderIconStyle =
            entries.firstOrNull { it.key == key } ?: White
    }
}

/**
 * 用户可自定义的外观色。
 *
 * 只包含金色渐变的两端：其余语义色（绿/红/灰等）不随用户改变，
 * 避免自定义配色把错误态、成功态也染成金色而失去语义。
 */
data class AppColors(
    val goldStart: Color,
    val goldEnd: Color,
) {
    /** 金色文字：深金，在浅色底上比亮金更清晰。 */
    val goldText: Color get() = goldEnd

    /**
     * 供应商区分色：首位跟随自定义金，其余为固定高区分度色。
     *
     * 供需要「按供应商着色」的地方使用（可用账号占比条、图例等）；
     * 按索引取用，故顺序即是稳定性的一部分，不要随手插色。
     */
    val providerPalette: List<Color> get() = listOf(
        goldStart,          // 金——首位供应商
        Color(0xFF3B82F6),  // 蓝
        Color(0xFF10B981),  // 绿
        Color(0xFF8B5CF6),  // 紫
        Color(0xFFF59E0B),  // 橙
        Color(0xFFEC4899),  // 粉
        Color(0xFF06B6D4),  // 青
    )
}

/** 默认黑金配色。 */
val defaultAppColors = AppColors(GoldAccent, GoldText)

/** 当前生效的外观色；由 [AiGatewayTheme] 提供，UI 里用 `LocalAppColors.current` 读取。 */
val LocalAppColors = staticCompositionLocalOf { defaultAppColors }

/**
 * 解析 `#RRGGBB` 或 `RRGGBB`（大小写不敏感）为不透明颜色；非法输入返回 null。
 */
fun parseHexColor(input: String): Color? {
    val raw = input.trim().removePrefix("#")
    if (raw.length != 6) return null
    val value = raw.toLongOrNull(16) ?: return null
    return Color(0xFF000000L or value)
}

/** 输出 `#RRGGBB`（大写）。 */
fun formatHex(color: Color): String =
    String.format(Locale.US, "#%06X", color.toArgb() and 0xFFFFFF)
