package com.example.notifyforwarder

import android.animation.LayoutTransition
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** dp 转换（顶层扩展，同包内任意文件可直接调用） */
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
fun View.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

/**
 * 通用 UI 工具库：C-Learn 风格圆角大卡片 / 柔和渐变 / 悬浮动效。
 * 全部使用 Android 系统 API，不引入任何第三方库。
 */
object UiKit {

    /** 大圆角卡片容器（v4.8：默认轻玻璃；显式传 bg 时保持纯色） */
    fun card(
        ctx: Context,
        p: Theme.Palette,
        radius: Int = 18,
        pad: Int = 16,
        bg: String? = null
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = if (bg == null) GlassKit.cardDrawable(ctx, p, radius)
        else Theme.rounded(bg, radius, p.divider)
        setPadding(ctx.dp(pad), ctx.dp(pad), ctx.dp(pad), ctx.dp(pad))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = ctx.dp(12) }
        cardHoverEffect(this)
    }

    /** 文字 */
    fun text(
        ctx: Context,
        content: String,
        size: Float,
        color: String,
        bold: Boolean = false,
        maxLines: Int = Int.MAX_VALUE
    ): TextView = TextView(ctx).apply {
        text = content
        textSize = size
        setTextColor(Color.parseColor(color))
        if (bold) setTypeface(null, Typeface.BOLD)
        this.maxLines = maxLines
        if (maxLines != Int.MAX_VALUE) ellipsize = android.text.TextUtils.TruncateAt.END
    }

    /** 渐变主按钮 */
    fun primaryButton(
        ctx: Context,
        label: String,
        p: Theme.Palette,
        onClick: () -> Unit,
        height: Int = 40
    ): TextView = TextView(ctx).apply {
        text = label
        textSize = 14f
        setTextColor(Color.WHITE)
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        background = Theme.gradient(p.accent, p.accent2, 20)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ctx.dp(height)
        ).apply { rightMargin = ctx.dp(8) }
        setPadding(ctx.dp(16), 0, ctx.dp(16), 0)
        setOnClickListener { onClick() }
        pressEffect(this)
        // v4.8：主按钮液态光泽扫过
        post { GlassKit.sheen(this) }
    }

    /** 描边次按钮 */
    fun ghostButton(
        ctx: Context,
        label: String,
        p: Theme.Palette,
        onClick: () -> Unit,
        height: Int = 40
    ): TextView = TextView(ctx).apply {
        text = label
        textSize = 13f
        setTextColor(Color.parseColor(p.accent))
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        background = Theme.rounded(p.cardSoft, 20, p.accent)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ctx.dp(height)
        ).apply { rightMargin = ctx.dp(8) }
        setPadding(ctx.dp(14), 0, ctx.dp(14), 0)
        setOnClickListener { onClick() }
        pressEffect(this)
    }

    /** 小号操作按钮（完成 / 删除 / 加日历） */
    fun tinyButton(
        ctx: Context,
        label: String,
        p: Theme.Palette,
        tone: String = "accent",
        onClick: () -> Unit
    ): TextView {
        val (bg, fg) = when (tone) {
            "danger" -> p.danger to "#FFFFFF"
            "success" -> p.success to "#FFFFFF"
            "soft" -> p.cardSoft to p.textSecondary
            else -> p.accent to "#FFFFFF"
        }
        return TextView(ctx).apply {
            text = label
            textSize = 12f
            setTextColor(Color.parseColor(fg))
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = Theme.rounded(bg, 14)
            setPadding(ctx.dp(10), ctx.dp(5), ctx.dp(10), ctx.dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = ctx.dp(6) }
            setOnClickListener { onClick() }
            pressEffect(this)
        }
    }

    /** 来源 APP 圆形徽章 */
    fun badge(ctx: Context, app: String, size: Int = 36): TextView = TextView(ctx).apply {
        text = AppSource.badge(app)
        textSize = 13f
        setTextColor(Color.WHITE)
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(ctx.dp(size), ctx.dp(size)).apply { rightMargin = ctx.dp(10) }
        background = Theme.circle(AppSource.colorHex(app))
    }

    /**
     * v8.0：任务类型标签「浅底深字」，雾色系低饱和：
     * 打卡雾青绿、作业雾琥珀、考试雾红、消息雾蓝紫、普通冷灰。
     * 色值定义在 TaskType.chipBgHex / chipFgHex。
     */
    fun chip(ctx: Context, taskType: String): TextView = TextView(ctx).apply {
        text = TaskType.shortLabel(taskType)
        textSize = 11f
        setTextColor(Color.parseColor(TaskType.chipFgHex(taskType)))
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(ctx.dp(8), ctx.dp(2), ctx.dp(8), ctx.dp(2))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = ctx.dp(6) }
        background = Theme.rounded(TaskType.chipBgHex(taskType), 10)
    }

    /**
     * 重点作业标识（MOOC / 知到 / 学习通的作业类待办叠加），
     * v8.0：雾琥珀 → 雾青绿渐变 chip，区别于普通作业。纯展示，不改动任何待办数据。
     */
    fun keyHomeworkChip(ctx: Context): TextView = TextView(ctx).apply {
        text = "重点作业"
        textSize = 10f
        setTextColor(Color.WHITE)
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(ctx.dp(7), ctx.dp(2), ctx.dp(7), ctx.dp(2))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = ctx.dp(6) }
        background = Theme.gradient("#D09550", "#2FA890", 10)
    }

    /**
     * 优先级 chip。v8.1：高亮雾红（带呼吸脉冲）、中亮雾橙、低亮雾青绿。
     * 降饱和但保留语义、整体提亮，优先级取值仍来自原有 Priority 字段。
     */
    fun priorityChip(ctx: Context, priority: String): TextView = TextView(ctx).apply {
        text = "优先级${Priority.label(priority)}"
        textSize = 10f
        setTextColor(Color.WHITE)
        setTypeface(null, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(ctx.dp(7), ctx.dp(2), ctx.dp(7), ctx.dp(2))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = ctx.dp(6) }
        background = Theme.rounded(
            when (priority) {
                Priority.HIGH -> "#D9707C"
                Priority.MID -> "#D09550"
                else -> "#2FA890"
            }, 10
        )
        if (priority == Priority.HIGH) pulse(this)
    }

    /** 高优先级呼吸脉冲：v4.5 统一委托 JellyAnim */
    fun pulse(view: View) {
        JellyAnim.pulse(view)
    }

    /** 分割线 */
    fun divider(ctx: Context, p: Theme.Palette): View = View(ctx).apply {
        setBackgroundColor(Color.parseColor(p.divider))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 1
        ).apply { topMargin = ctx.dp(8); bottomMargin = ctx.dp(8) }
    }

    /** 统计卡片（2x2 网格中的单个卡片） */
    fun statCard(
        ctx: Context,
        p: Theme.Palette,
        label: String,
        value: String,
        unit: String,
        accent: String,
        icon: String
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = Theme.rounded(p.card, 18, p.divider)
        setPadding(ctx.dp(14), ctx.dp(14), ctx.dp(14), ctx.dp(14))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { rightMargin = ctx.dp(6) }

        // 第一行：图标 + 标签
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(TextView(ctx).apply {
            text = icon
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = ctx.dp(5) }
        })
        head.addView(text(ctx, label, 11f, p.textMuted))
        addView(head)

        // 第二行：数值 + 单位
        val valueRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        valueRow.addView(text(ctx, value, 26f, accent, bold = true))
        valueRow.addView(text(ctx, unit, 11f, p.textMuted).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = ctx.dp(3); bottomMargin = ctx.dp(4) }
        })
        addView(valueRow)
    }

    /** 功能入口卡片（图标 + 标题 + 副标题 + 箭头） */
    fun entryCard(
        ctx: Context,
        p: Theme.Palette,
        icon: String,
        title: String,
        subtitle: String,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = Theme.rounded(p.card, 18, p.divider)
        setPadding(ctx.dp(14), ctx.dp(14), ctx.dp(14), ctx.dp(14))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { rightMargin = ctx.dp(6); bottomMargin = ctx.dp(10) }

        val iconBox = TextView(ctx).apply {
            text = icon
            textSize = 20f
            gravity = Gravity.CENTER
            background = Theme.gradient(p.accent, p.accent2, 14)
            layoutParams = LinearLayout.LayoutParams(ctx.dp(38), ctx.dp(38)).apply { rightMargin = ctx.dp(10) }
        }
        addView(iconBox)

        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(ctx, title, 14f, p.textPrimary, bold = true))
        col.addView(text(ctx, subtitle, 11f, p.textMuted).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ctx.dp(3) }
        })
        addView(col)
        setOnClickListener { onClick() }
        pressEffect(this)
    }

    /** 章节标题（左侧色条 + 标题 + 右侧操作文字） */
    fun section(
        ctx: Context,
        p: Theme.Palette,
        title: String,
        action: String? = null,
        onAction: (() -> Unit)? = null
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = ctx.dp(14); bottomMargin = ctx.dp(10) }

        addView(View(ctx).apply {
            setBackgroundColor(Color.parseColor(p.accent))
            layoutParams = LinearLayout.LayoutParams(ctx.dp(4), ctx.dp(16)).apply { rightMargin = ctx.dp(8) }
        })
        addView(text(ctx, title, 16f, p.textPrimary, bold = true))

        if (action != null) {
            addView(View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })
            addView(TextView(ctx).apply {
                text = action
                textSize = 12f
                setTextColor(Color.parseColor(p.accent))
                // v5.9：给「查看全部」加实体胶囊背景 + 按压反馈，明显是个可点按钮
                background = Theme.rounded(p.chip, 12)
                setPadding(ctx.dp(10), ctx.dp(5), ctx.dp(10), ctx.dp(5))
                isClickable = true
                setOnClickListener { onAction?.invoke() }
                pressEffect(this)
            })
        }
    }

    /**
     * v4.3 UI：果冻入场——淡入 + 上浮 + 轻微缩放回弹（规格 380ms / overshoot）。
     * delay 用于列表卡片错峰（stagger），形成流水感。
     */
    fun animateIn(view: View, delay: Long = 0) {
        view.alpha = 0f
        view.translationY = 18f
        view.scaleX = 0.985f
        view.scaleY = 0.985f
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f).scaleY(1f)
            .setDuration(380)
            .setStartDelay(delay)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.1f))
            .start()
    }

    /** 列表卡片错峰入场：v4.5 统一委托 JellyAnim */
    fun staggerIn(container: ViewGroup, stepMs: Long = 60) {
        JellyAnim.staggerIn(container, stepMs)
    }

    /**
     * v4.3 UI：果冻按压反馈——按下缩到 0.93（规格），回弹用 overshoot，
     * 快 160ms / 出场缓动，做到「弹而不腻」。
     */
    fun pressEffect(view: View, scale: Float = 0.93f) {
        // v4.5：所有按钮按压统一走 JellyAnim，保证全局手感一致
        JellyAnim.press(view)
    }

    /** 卡片悬浮反馈：极轻微缩放，不改透明度，避免影响内部文字可读性 */
    fun cardHoverEffect(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.994f).scaleY(0.994f)
                        .setDuration(140).setInterpolator(DecelerateInterpolator()).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f)
                        .setDuration(220).setInterpolator(DecelerateInterpolator()).start()
                }
            }
            false
        }
    }

    /** 列表增删平滑动画：新条目淡入、删除条目淡出，时长适中不卡顿 */
    fun softList(container: ViewGroup) {
        val t = LayoutTransition()
        t.setDuration(LayoutTransition.APPEARING, 280)
        t.setDuration(LayoutTransition.DISAPPEARING, 200)
        val decel = DecelerateInterpolator()
        t.setInterpolator(LayoutTransition.APPEARING, decel)
        t.setInterpolator(LayoutTransition.DISAPPEARING, AccelerateInterpolator())
        // 禁用整体重排动画，避免多条目同时位移产生抖动
        t.disableTransitionType(LayoutTransition.CHANGE_APPEARING)
        t.disableTransitionType(LayoutTransition.CHANGE_DISAPPEARING)
        container.layoutTransition = t
    }

    /** 弹窗统一柔和动画：淡入淡出 + 轻微位移，所有 AlertDialog 共用 */
    fun softDialog(dialog: AlertDialog): AlertDialog {
        dialog.window?.setWindowAnimations(R.style.DialogSoftAnimation)
        return dialog
    }
}
