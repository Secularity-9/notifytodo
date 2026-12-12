package com.example.notifyforwarder

import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * 主题系统（C-Learn 风格现代化仪表盘）。
 *
 * 浅色 / 深色两套配色，运行时切换。全部用代码定义，不依赖 XML 资源，
 * 因此切换主题只需重建当前页面，不需要重启进程。
 */
object Theme {
    const val MODE_LIGHT = "light"
    const val MODE_DARK = "dark"

    /** 一套完整配色 */
    data class Palette(
        val isDark: Boolean,
        val bg: String,            // 页面背景
        val card: String,          // 主卡片背景
        val cardSoft: String,      // 内嵌次级卡片
        val textPrimary: String,   // 主文字
        val textSecondary: String, // 次要文字
        val textMuted: String,     // 弱化文字
        val divider: String,       // 分割线 / 描边
        val accent: String,        // 强调色
        val accent2: String,       // 强调色渐变终点
        val bannerStart: String,   // 欢迎横幅渐变起点
        val bannerEnd: String,     // 欢迎横幅渐变终点
        val success: String,       // 完成绿
        val warning: String,       // 警告橙
        val danger: String,        // 危险红
        val chip: String           // 浅色标签底
    )

    /**
     * 浅色（v8.1 提亮）：清透雾蓝白底 + 明亮雾青/雾蓝紫低饱和渐变。
     * 设计原则：在 v8.0「低饱和、克制、通透玻璃」基础上整体提亮，去掉灰暗沉闷感；
     * 避免高饱和宝蓝与纯蓝大色块；主按钮用明亮青蓝→雾蓝紫渐变；
     * 局部点缀蓝绿色，整体清爽、通透、有科技感。
     */
    val LIGHT = Palette(
        isDark = false,
        bg = "#F4F8FB",            // 清透雾蓝白底（比 #EDF1F4 更亮、更干净）
        card = "#FFFFFF",          // 卡片纯白，配玻璃半透明由 GlassKit 处理
        cardSoft = "#F2F7FA",      // 内嵌次级层（淡青灰）
        textPrimary = "#2A3540",   // 深冷灰（非纯黑）
        textSecondary = "#566A77", // 雾蓝灰
        textMuted = "#9AACB7",     // 弱化冷灰
        divider = "#E3EDF2",       // 极淡冷灰描边
        // 主渐变：明亮青蓝 → 雾蓝紫（提亮但保持低饱和）
        accent = "#5E90A8",
        accent2 = "#7E82C4",
        bannerStart = "#7FC4CC",   // 清亮青
        bannerEnd = "#A99FE0",     // 清亮淡紫
        // 语义色提亮但保留辨识度（点缀用蓝绿）
        success = "#2FA890",
        warning = "#D09550",
        danger = "#D9707C",
        chip = "#EAF3F7"
    )

    /** 深色（v8.1）：深冷灰蓝底 + 提亮雾青雾紫，低饱和 */
    val DARK = Palette(
        isDark = true,
        bg = "#16212A",            // 深冷灰蓝（比旧版略提亮，非纯蓝）
        card = "#22303B",
        cardSoft = "#32424F",
        textPrimary = "#EEF4F7",
        textSecondary = "#C4D2DA",
        textMuted = "#8FA3AE",
        divider = "#3A4B57",
        accent = "#8FBAC8",        // 雾青（深色下提亮保证对比）
        accent2 = "#B6AFE0",       // 雾紫
        bannerStart = "#4A737D",
        bannerEnd = "#6E6A96",
        success = "#5CC0AC",
        warning = "#DBA96E",
        danger = "#E0858E",
        chip = "#2E4350"
    )

    fun of(mode: String): Palette = if (mode == MODE_DARK) DARK else LIGHT
    fun isDark(mode: String): Boolean = mode == MODE_DARK

    /** 圆角矩形背景 */
    fun rounded(bg: String, radiusDp: Int, stroke: String? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor(bg))
            cornerRadius = radiusDp.toFloat()
            if (stroke != null) setStroke(1, Color.parseColor(stroke))
        }

    /** 线性渐变背景（欢迎横幅 / 强调块） */
    fun gradient(start: String, end: String, radiusDp: Int): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor(start), Color.parseColor(end))
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp.toFloat()
        }

    /** 圆形背景（来源徽章） */
    fun circle(color: String): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.parseColor(color))
    }
}
