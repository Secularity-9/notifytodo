package com.example.notifyforwarder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.Executors

/**
 * v6.6 NB 增量训练调度器。
 *
 * 触发时机：
 * - 自动：设备「正在充电 + 屏幕关闭（空闲）」时才训练——避免占用前台性能、耗电，
 *   也符合用户「仅设备充电空闲时增量更新模型权重」的要求。
 * - 手动兜底：用户点「立即训练」时强制训练（force=true），防止学生设备长期不充电
 *   导致模型永远不更新（吸取「AI 兜底从没触发过」的教训）。
 *
 * 防灾难性遗忘由 NbClassifier.learn 内部的学习率 + EWC-lite 漂移约束保证；
 * 本类只负责「何时训练 + 读写 DB + 增量喂样本」。
 */
object NbTrainer {
    private const val TAG = "NbTrainer"
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nb-trainer").apply { isDaemon = true }
    }
    private var receiverRegistered = false
    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // 收到充电/息屏广播，尝试在空闲时训练
            trainIfIdle(context.applicationContext)
        }
    }

    /** 在通知监听服务里调用：注册电源+息屏广播，仅在充电空闲时增量训练 */
    fun register(context: Context) {
        if (receiverRegistered) return
        try {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            context.registerReceiver(powerReceiver, f)
            receiverRegistered = true
            Log.i(TAG, "充电空闲训练广播已注册")
        } catch (e: Exception) {
            Log.w(TAG, "注册训练广播失败：${Privacy.mask(e.message)}")
        }
    }

    fun unregister(context: Context) {
        if (!receiverRegistered) return
        try { context.unregisterReceiver(powerReceiver) } catch (e: Exception) {}
        receiverRegistered = false
    }

    /** 是否正在充电 */
    fun isCharging(context: Context): Boolean {
        val battery = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return false
        return battery.isCharging
    }

    /** 是否空闲（屏幕关闭） */
    fun isIdle(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return !pm.isScreenOn
    }

    /** 自动触发：仅充电 + 空闲时训练；否则跳过（本节课后/夜间充电自然会跑） */
    fun trainIfIdle(context: Context) {
        executor.execute {
            if (!isCharging(context) || !isIdle(context)) return@execute
            doTrain(context, force = false)
        }
    }

    /** 手动兜底：无条件训练（UI「立即训练」按钮调用） */
    fun trainNow(context: Context, onDone: ((Int) -> Unit)? = null) {
        executor.execute {
            val n = doTrain(context, force = true)
            onDone?.invoke(n)
        }
    }

    /** 训练核心：读未训练样本 → 增量更新模型 → 写回并标记。返回本次并入的样本数 */
    private fun doTrain(context: Context, force: Boolean): Int {
        return try {
            val db = DbProvider.get(context)
            val pending = db.pendingNbSamples()
            if (pending.isEmpty()) return 0
            val all = db.allNbSamples()
            if (all.size < NbClassifier.MIN_TRAIN_PER_CLASS * 2) {
                // 样本还不够冷启动门槛，先不训练（避免极小样本把模型带偏）；样本仍留在库里等积累
                Log.i(TAG, "样本不足 ${all.size} 条，暂不训练（冷启动回退关键词规则）")
                return 0
            }
            // v8.7 二分类训练：IDF 用待办/忽略两类并集；布尔标签原样喂给 learn
            val idf = NbClassifier.computeIdf(
                all.filter { it.label }.map { it.content },
                all.filter { !it.label }.map { it.content }
            )
            val model = db.loadNbModel()
            val pairs = pending.map { it.content to it.label }
            val updated = NbClassifier.learn(model, pairs, idf)
            db.saveNbModel(updated)
            db.markNbSamplesTrained(pending.map { it.id })
            Log.i(TAG, "二分类训练完成：并入 ${pending.size} 条，模型累计待办${updated.todo.docCount}/忽略${updated.ignore.docCount}")
            pending.size
        } catch (e: Exception) {
            Log.e(TAG, "训练失败：${Privacy.mask(e.message)}")
            0
        }
    }
}
