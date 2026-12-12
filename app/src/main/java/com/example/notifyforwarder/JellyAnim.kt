package com.example.notifyforwarder

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

/**
 * 果冻动效工具（源自用户提供的 JellyAnim 设计，适配现有项目）。
 *
 * 对应两条曲线：
 *   ease-jelly → OvershootInterpolator(TENSION)，按压缩小后弹回；
 *   ease-out   → DecelerateInterpolator，柔和不拖沓。
 *
 * 适配说明：原版 pulse 用了 androidx.dynamicanimation 的 SpringAnimation，
 * 本项目坚持「零第三方依赖」，这里改用系统 OvershootInterpolator 实现同等回弹观感。
 *
 * 用法：
 *   JellyAnim.press(view)              // 所有按钮按压
 *   JellyAnim.pageInActivity(activity) // 所有页面进入转场
 *   JellyAnim.cardIn(card, index)      // 列表卡片错峰入场
 *   JellyAnim.removeCard(card) { ... } // 删除坍缩后回调
 *   JellyAnim.pulse(view)              // 高优先级呼吸脉冲
 *   JellyAnim.checkBox(view, checked)  // 勾选回弹
 */
object JellyAnim {

    /** 回弹张力：对应 overshoot 1.56 */
    private const val TENSION = 1.5f

    /** 按钮 / 可点击元素：按下缩到 0.93，再果冻弹回 */
    fun press(view: View) {
        if (GlassKit.reducedMotion(view.context)) return
        val easeOut = DecelerateInterpolator()
        val jelly = OvershootInterpolator(TENSION)
        view.setOnTouchListener { v, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.93f).scaleY(0.93f).alpha(0.9f)
                        .setDuration(160).setInterpolator(easeOut).start()
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(260).setInterpolator(jelly).start()
                }
            }
            false
        }
    }

    /** 页面转场：根布局淡入 + 上浮 18dp + 轻微缩放，果冻回弹 */
    fun pageIn(view: View) {
        if (GlassKit.reducedMotion(view.context)) {
            view.alpha = 1f; view.translationY = 0f; view.scaleX = 1f; view.scaleY = 1f
            return
        }
        view.alpha = 0f
        view.translationY = dp(view, 18f)
        view.scaleX = 0.985f
        view.scaleY = 0.985f
        view.animate()
            .alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setDuration(380)
            .setInterpolator(OvershootInterpolator(1.2f))
            .start()
    }

    /** 对整个 Activity 的内容根应用页面弹入 */
    fun pageInActivity(activity: Activity) {
        val content = activity.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
        val root = content?.getChildAt(0) ?: content ?: activity.window?.decorView
        if (root != null) pageIn(root)
    }

    /** 列表卡片错峰入场：每张延迟 index*60ms */
    fun cardIn(view: View, index: Int = 0) {
        if (GlassKit.reducedMotion(view.context)) {
            view.alpha = 1f; view.translationY = 0f; view.scaleX = 1f; view.scaleY = 1f
            return
        }
        view.alpha = 0f
        view.translationY = dp(view, 12f)
        view.scaleX = 0.96f
        view.scaleY = 0.96f
        view.animate()
            .alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setStartDelay(index * 60L)
            .setDuration(450)
            .setInterpolator(OvershootInterpolator(1.1f))
            .start()
    }

    /** 容器卡片错峰入场 */
    fun staggerIn(container: ViewGroup, stepMs: Long = 60) {
        for (i in 0 until container.childCount) {
            container.getChildAt(i)?.let { cardIn(it, i) }
        }
    }

    /** 删除坍缩：缩小上移淡出 → 高度归零 → 回调真正移除数据 */
    fun removeCard(view: View, onEnd: () -> Unit) {
        view.animate()
            .alpha(0f).scaleX(0.85f).scaleY(0.85f).translationY(-dp(view, 10f))
            .setDuration(320)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction {
                val lp = view.layoutParams
                val startH = view.height
                ValueAnimator.ofInt(startH, 0).apply {
                    duration = 200
                    addUpdateListener {
                        lp.height = it.animatedValue as Int
                        view.layoutParams = lp
                    }
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                            view.layoutParams = lp
                            onEnd()
                        }
                    })
                    start()
                }
            }.start()
    }

    /** 高优先级徽章：2s 一次呼吸脉冲（纯系统动画，无第三方依赖） */
    fun pulse(view: View) {
        if (GlassKit.reducedMotion(view.context)) return
        view.postDelayed(object : Runnable {
            override fun run() {
                if (!view.isAttachedToWindow) return
                view.animate().scaleX(1.12f).scaleY(1.12f)
                    .setDuration(200)
                    .withEndAction {
                        view.animate().scaleX(1f).scaleY(1f)
                            .setDuration(260)
                            .setInterpolator(OvershootInterpolator(TENSION))
                            .withEndAction { view.postDelayed(this, 2000) }
                            .start()
                    }.start()
            }
        }, 2000)
    }

    /** 复选框勾选：果冻放大 */
    fun checkBox(view: View, checked: Boolean) {
        val s = if (checked) 1.08f else 1f
        view.animate().scaleX(s).scaleY(s)
            .setDuration(200)
            .setInterpolator(OvershootInterpolator(TENSION))
            .start()
    }

    private fun dp(view: View, v: Float) = v * view.resources.displayMetrics.density
}
