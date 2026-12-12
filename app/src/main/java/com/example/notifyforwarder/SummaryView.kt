package com.example.notifyforwarder

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 结构化总结视图（v4.7）。
 *
 * 把 ReviewGenerator 生成的纯文本复盘解析为「已完成 / 逾期 / 明天任务」三个分区，
 * 渲染为渐变横幅 + 统计条 + 分区卡片 + 时间 chip + 友好空状态。
 *
 * 只负责"呈现"：生成逻辑、复制内容完全不变，一键复制仍是原始全文。
 * 文本中识别不到任何已知分区时返回 null，调用方降级显示原文，保证不丢内容。
 */
object SummaryView {

    private data class Item(val body: String, val time: String)
    private data class Section(
        val icon: String,
        val title: String,
        val shortLabel: String,
        val color: String,
        val items: List<Item>,
        val emptyHint: String
    )

    private val RE_TAIL_TIME = Regex("（([^）]+)）\\s*$")
    private val RE_DATE = Regex("^\\s*(?:今日复盘|实时总结)\\s+(\\S+)")

    /**
     * @return 结构化视图；无法解析时返回 null（调用方降级显示原文）
     */
    fun build(ctx: Context, p: Theme.Palette, text: String): LinearLayout? {
        val sections = parse(text, p) ?: return null

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // ① 渐变横幅：标题 + 日期 + 本地隐私说明
        val date = RE_DATE.find(text)?.groupValues?.getOrNull(1) ?: ""
        val banner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.gradient(p.bannerStart, p.bannerEnd, 18)
            setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = ctx.dp(10) }
        }
        banner.addView(UiKit.text(ctx, "今日复盘", 17f, "#FFFFFF", bold = true))
        banner.addView(
            UiKit.text(
                ctx,
                if (date.isNotBlank()) "$date · 本地生成，不上传任何内容" else "本地生成，不上传任何内容",
                11f, "#E0E7FF"
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = ctx.dp(4) }
            }
        )
        root.addView(banner)

        // ② 紧凑统计条：三项数量一目了然
        val statRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = ctx.dp(10) }
        }
        sections.forEachIndexed { i, sec ->
            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = Theme.rounded(p.cardSoft, 12, p.divider)
                setPadding(ctx.dp(6), ctx.dp(9), ctx.dp(6), ctx.dp(9))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = if (i < sections.size - 1) ctx.dp(5) else 0
                }
            }
            cell.addView(UiKit.text(ctx, sec.shortLabel, 10f, p.textMuted))
            cell.addView(
                UiKit.text(ctx, sec.items.size.toString(), 20f, sec.color, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = ctx.dp(2) }
                }
            )
            statRow.addView(cell)
        }
        root.addView(statRow)

        // ③ 分区卡片：按文本出现顺序（已完成 / 逾期 / 明天）
        for (sec in sections) root.addView(sectionCard(ctx, p, sec))

        return root
    }

    /** 单个分区卡片 */
    private fun sectionCard(ctx: Context, p: Theme.Palette, sec: Section): LinearLayout {
        val card = UiKit.card(ctx, p, radius = 16, pad = 12)

        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(ctx).apply {
            text = sec.icon
            textSize = 14f
            gravity = Gravity.CENTER
            background = Theme.rounded(p.cardSoft, 10)
            layoutParams = LinearLayout.LayoutParams(ctx.dp(28), ctx.dp(28)).apply { rightMargin = ctx.dp(8) }
        })
        head.addView(UiKit.text(ctx, sec.title, 14f, p.textPrimary, bold = true))
        head.addView(UiKit.text(ctx, "${sec.items.size} 项", 10f, sec.color, bold = true).apply {
            background = Theme.rounded(p.cardSoft, 10)
            setPadding(ctx.dp(7), ctx.dp(3), ctx.dp(7), ctx.dp(3))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                gravity = Gravity.END
            }
        })
        card.addView(head)

        if (sec.items.isEmpty()) {
            card.addView(UiKit.text(ctx, sec.emptyHint, 12f, p.textMuted).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = ctx.dp(10); bottomMargin = ctx.dp(4) }
            })
        } else {
            card.addView(android.view.View(ctx).apply {
                setBackgroundColor(android.graphics.Color.parseColor(p.divider))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 1
                ).apply { topMargin = ctx.dp(10); bottomMargin = ctx.dp(6) }
            })
            for (item in sec.items) card.addView(itemRow(ctx, p, sec.color, item))
        }
        return card
    }

    /** 单条待办：圆点 + 标题 + 右侧时间 chip */
    private fun itemRow(ctx: Context, p: Theme.Palette, color: String, item: Item): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = ctx.dp(7) }
        }
        row.addView(UiKit.text(ctx, "•", 13f, color, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = ctx.dp(6) }
        })
        row.addView(UiKit.text(ctx, item.body, 12f, p.textPrimary, maxLines = 2).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (item.time.isNotBlank()) {
            row.addView(UiKit.text(ctx, item.time, 10f, color).apply {
                background = Theme.rounded(p.cardSoft, 8)
                setPadding(ctx.dp(6), ctx.dp(2), ctx.dp(6), ctx.dp(2))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = ctx.dp(6) }
            })
        }
        return row
    }

    /** 把复盘纯文本解析成分区数据；无已知分区返回 null */
    private fun parse(text: String, p: Theme.Palette): List<Section>? {
        val result = mutableListOf<Section>()
        var icon = ""
        var title = ""
        var short = ""
        var color = ""
        var hint = ""
        var items = mutableListOf<Item>()

        fun flush() {
            if (title.isNotEmpty()) {
                result.add(Section(icon, title, short, color, items.toList(), hint))
            }
        }

        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.startsWith("✅") -> {
                    flush()
                    icon = "✅"; title = "已完成待办"; short = "已完成"
                    color = p.success; hint = "今天还没有完成项，继续加油 🌱"
                    items = mutableListOf()
                }
                line.startsWith("⚠") -> {
                    flush()
                    icon = "⚠️"; title = "逾期待办"; short = "逾期"
                    color = p.danger; hint = "没有逾期，节奏很稳 👍"
                    items = mutableListOf()
                }
                line.startsWith("📅") -> {
                    flush()
                    icon = "📅"; title = "明天任务"; short = "明日"
                    color = p.accent; hint = "明天暂无安排，好好休息 🌙"
                    items = mutableListOf()
                }
                line.startsWith("- ") && title.isNotEmpty() -> {
                    var body = line.removePrefix("- ").trim()
                    var time = ""
                    RE_TAIL_TIME.find(body)?.let { m ->
                        time = m.groupValues[1]
                        body = body.substring(0, m.range.first).trim()
                    }
                    items.add(Item(body, time))
                }
            }
        }
        flush()
        return result.takeIf { it.isNotEmpty() }
    }
}
