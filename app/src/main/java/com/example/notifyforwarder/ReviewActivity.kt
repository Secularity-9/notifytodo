package com.example.notifyforwarder

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Date

/**
 * 复盘展示页：每晚 22 点（或用户设定时间）的复盘通知点击后进入这里，
 * 支持「一键复制全文」。也可从主界面手动生成复盘后查看。
 *
 * v4.7：由裸 TextView 升级为结构化卡片视图（SummaryView），
 * 与首页「实时总结」弹窗共用同一套视觉，复制内容仍是原始全文。
 */
class ReviewActivity : Activity() {

    companion object {
        const val EXTRA_TEXT = "review_text"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val reviewText = intent.getStringExtra(EXTRA_TEXT)
            ?: DbProvider.get(this).getReviewLog(TimeUtil.dateStr(Date()))
            ?: "暂无复盘数据"
        val p = Theme.of(LocalConfig(this).themeMode)

        // v4.7：结构化视图；解析失败降级为原文，保证任何情况下内容不丢
        val body = SummaryView.build(this, p, reviewText) ?: TextView(this).apply {
            text = reviewText
            textSize = 14f
            setTextColor(Color.parseColor(p.textPrimary))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(p.bg))
            addView(body)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(p.bg))
        }
        // v8.14.22：竖向 LinearLayout 里 weight 只作用于高度，width=0 会让整张卡 0 像素宽 → 内容不可见
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        // 底部固定操作栏：复制 / 关闭（不随内容滚动）
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor(p.card))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val copyBtn = UiKit.primaryButton(this, "📋 一键复制全文", p, {
            val cm = applicationContext.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("今日复盘", reviewText))
            Toast.makeText(this@ReviewActivity, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
        })
        copyBtn.layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(6) }
        bottomBar.addView(copyBtn)

        val closeBtn = UiKit.ghostButton(this, "关闭", p, { finish() })
        closeBtn.layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(6) }
        bottomBar.addView(closeBtn)
        root.addView(bottomBar)

        setContentView(root)
        // 页面进入走果冻弹入；内容卡片错峰入场
        JellyAnim.pageInActivity(this)
        UiKit.animateIn(body)
        if (body is ViewGroup) UiKit.staggerIn(body)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
