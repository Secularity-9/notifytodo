package com.example.notifyforwarder

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.View
import android.view.animation.Interpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator

/**
 * 液态玻璃 + 苹果风动效工具（与 UI 规格文档第六节参数对齐，零第三方依赖）。
 *
 * 曲线：
 *   EASE_APPLE = cubic-bezier(0.32,0.72,0,1)  苹果标准出场；
 *   EASE_JELLY = overshoot 1.42                克制回弹（不浮夸）；
 *   EASE_OUT   = cubic-bezier(0.22,1,0.36,1)。
 *
 * 无障碍：系统开启「减少动态效果」(ANIMATOR_DURATION_SCALE=0) 时，
 * [reducedMotion] 返回 true，所有动画入口直接跳过，UI 落终态。
 *
 * 玻璃观感：minSdk 23 无法用真·背景模糊（API31+ 的 RenderEffect / 第三方 BlurView），
 * 采用文档约定的降级方案——半透明填充 + 圆角 + 高光描边 + elevation，深浅主题各一套。
 */
object GlassKit {

    val EASE_APPLE: Interpolator = PathInterpolator(0.32f, 0.72f, 0f, 1f)
    val EASE_JELLY: Interpolator = OvershootInterpolator(1.42f)
    val EASE_OUT: Interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    /** 系统「减少动态效果」开启时为 true；读取失败按未开启处理 */
    fun reducedMotion(ctx: Context): Boolean = try {
        Settings.Global.getFloat(
            ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) == 0f
    } catch (e: Exception) {
        false
    }

    /**
     * Dock / 浮层玻璃背景（主题适配）。
     * v4.9：改为上浅下深的半透明渐变，保留环境光斑透出的同时让玻璃有厚度与层次，
     * 不再是一整片死白。渐变 + 高光描边模拟玻璃顶面的反光。
     */
    fun pillDrawable(ctx: Context, p: Theme.Palette): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        if (p.isDark) {
            intArrayOf(Color.parseColor("#E02B3944"), Color.parseColor("#D624323D"))
        } else {
            intArrayOf(Color.parseColor("#FBFDFF"), Color.parseColor("#F1F7FA"))
        }
    ).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = ctx.dp(24).toFloat()
        setStroke(1, Color.parseColor(if (p.isDark) "#33FFFFFF" else "#CCFFFFFF"))
    }

    /** 内容卡片轻玻璃背景（主题适配，v8.1 提亮：更白的半透明填充 + 更亮的描边） */
    fun cardDrawable(ctx: Context, p: Theme.Palette, radiusDp: Int = 18): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = ctx.dp(radiusDp).toFloat()
            setColor(Color.parseColor(if (p.isDark) "#D0273541" else "#E2FFFFFF"))
            setStroke(1, Color.parseColor(if (p.isDark) "#2BFFFFFF" else "#BDFFFFFF"))
        }

    /**
     * Tab 激活胶囊（v8.0）：低饱和青灰→雾蓝紫渐变实心胶囊，选中态一眼可辨。
     * 浅色用主渐变 accent→accent2 配白字；深色用提亮一档的雾青雾紫，保证白色图标/文字对比度。
     */
    fun spotDrawable(ctx: Context, p: Theme.Palette): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        if (p.isDark) {
            intArrayOf(Color.parseColor("#5E8C99"), Color.parseColor("#827BB0"))
        } else {
            intArrayOf(Color.parseColor("#5E90A8"), Color.parseColor("#7E82C4"))
        }
    ).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = ctx.dp(15).toFloat()
        setStroke(1, Color.parseColor(if (p.isDark) "#3BFFFFFF" else "#6EFFFFFF"))
    }

    /** 背景环境光斑：径向渐变圆（中心主题色→边缘透明） */
    fun glowDrawable(ctx: Context, color: String): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Color.parseColor(color), Color.TRANSPARENT)
    ).apply {
        shape = GradientDrawable.OVAL
        gradientType = GradientDrawable.RADIAL_GRADIENT
        gradientRadius = ctx.dp(130).toFloat()
        setGradientCenter(0.5f, 0.5f)
    }

    /** 环境光斑缓慢漂移（对应 @keyframes floatA / floatB） */
    fun floatLight(
        dot: View, fromX: Float, toX: Float, fromY: Float, toY: Float,
        fromScale: Float, toScale: Float, duration: Long = 15000L
    ) {
        if (reducedMotion(dot.context)) return
        ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = EASE_APPLE
            addUpdateListener { a ->
                val t = a.animatedFraction
                dot.translationX = fromX + (toX - fromX) * t
                dot.translationY = fromY + (toY - fromY) * t
                val s = fromScale + (toScale - fromScale) * t
                dot.scaleX = s
                dot.scaleY = s
            }
            start()
        }
    }

    /** 顶部高光循环扫过（对应 .hero::before sheen 5.5s） */
    fun sheen(view: View, duration: Long = 5500L) {
        if (reducedMotion(view.context)) return
        view.post {
            val w = view.width
            val h = view.height
            if (w <= 0 || h <= 0) return@post
            val bandW = (w * 0.55f).toInt().coerceAtLeast(1)
            val gd = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.parseColor("#4DFFFFFF"),
                    Color.TRANSPARENT
                )
            ).apply { setBounds(-bandW, 0, 0, h) }
            view.overlay.add(gd)
            ValueAnimator.ofInt(-bandW, w + bandW).apply {
                this.duration = duration
                repeatCount = ValueAnimator.INFINITE
                interpolator = EASE_OUT
                addUpdateListener {
                    val x = it.animatedValue as Int
                    gd.setBounds(x, 0, x + bandW, h)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        view.overlay.remove(gd)
                    }
                })
                start()
            }
        }
    }

    /**
     * Tab 激活光斑平滑过渡：旧光斑淡出缩小、新光斑弹入（非瞬间跳变）。
     * @param spots 每个 Tab 的光斑 View，顺序与 Tab 一致
     */
    fun switchSpot(spots: List<View>, index: Int) {
        if (reducedMotion(spots.firstOrNull()?.context ?: return)) {
            spots.forEachIndexed { i, v ->
                v.alpha = if (i == index) 1f else 0f
                v.scaleX = if (i == index) 1f else 0.6f
                v.scaleY = if (i == index) 1f else 0.6f
            }
            return
        }
        spots.forEachIndexed { i, v ->
            val on = i == index
            v.animate().alpha(if (on) 1f else 0f)
                .scaleX(if (on) 1f else 0.6f)
                .scaleY(if (on) 1f else 0.6f)
                .setDuration(if (on) 440 else 300)
                .setInterpolator(if (on) EASE_JELLY else EASE_APPLE)
                .start()
        }
    }

    /** 按压回弹：按下 180ms 缩到 .93，抬起走果冻曲线弹回 */
    fun pressBounce(view: View) {
        view.setOnTouchListener { v, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    if (!reducedMotion(v.context)) {
                        v.animate().scaleX(0.93f).scaleY(0.93f)
                            .setDuration(180).setInterpolator(EASE_JELLY).start()
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    if (!reducedMotion(v.context)) {
                        v.animate().scaleX(1f).scaleY(1f)
                            .setDuration(300).setInterpolator(EASE_JELLY).start()
                    }
                }
            }
            false
        }
    }

    /** 页面进入：透明度走苹果曲线，位移/缩放走果冻曲线 */
    fun pageIn(view: View) {
        if (reducedMotion(view.context)) {
            view.alpha = 1f; view.translationY = 0f; view.scaleX = 1f; view.scaleY = 1f
            return
        }
        view.alpha = 0f
        view.translationY = dp(view, 16f)
        view.scaleX = 0.988f
        view.scaleY = 0.988f
        ObjectAnimator.ofFloat(view, "alpha", 0f, 1f).apply {
            duration = 300; interpolator = EASE_APPLE; start()
        }
        ObjectAnimator.ofFloat(view, "translationY", dp(view, 16f), 0f).apply {
            duration = 440; interpolator = EASE_JELLY; start()
        }
        ObjectAnimator.ofFloat(view, "scaleX", 0.988f, 1f).apply {
            duration = 440; interpolator = EASE_JELLY; start()
        }
        ObjectAnimator.ofFloat(view, "scaleY", 0.988f, 1f).apply {
            duration = 440; interpolator = EASE_JELLY; start()
        }
    }

    private fun dp(view: View, v: Float) = v * view.resources.displayMetrics.density
}
