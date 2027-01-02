package com.asny374.twsair3pro.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.SizeF
import android.util.TypedValue
import android.widget.RemoteViews
import com.asny374.twsair3pro.R
import com.asny374.twsair3pro.bluetooth.GaiaClient
import com.asny374.twsair3pro.data.RefreshCfg
import com.asny374.twsair3pro.ui.MainActivity
import java.util.Locale

internal fun widgetConnectionText(connected: Boolean, cached: Boolean, status: String): String = when {
    !connected -> status
    cached -> "已连接(待同步)"
    else -> "已连接"
}

internal fun widgetAncDescription(label: String, connected: Boolean, liveAnc: Boolean, selected: Boolean): String {
    if (liveAnc && selected) return "$label，当前降噪模式"
    val previous = if (selected) "，上次降噪模式" else ""
    val action = when {
        !connected -> "未连接，点击打开应用"
        !liveAnc -> "状态待同步，点击切换"
        else -> "点击切换"
    }
    return "$label$previous，$action"
}

/**
 * 自适应桌面小部件（2x1 / 4x1 / 2x2 / 4x2，API 31+ 4 组规范尺寸映射 + 莫奈动态色）。
 * - 条目 6：小部件降噪切换不乐观伪造当前模式，走 GaiaClient.requestWidgetAncSwitch 等待 560 读回确认并展示切换中/失败提示；
 * - 条目 8：结合 lastRxAt 新鲜度标注，防止后台长探活窗口内把陈旧缓存装成实时。
 */
class TwsWidget : AppWidgetProvider() {

    companion object {
        const val ACTION_SET_ANC = "com.asny374.twsair3pro.WIDGET_SET_ANC"
        private val UI = Handler(Looper.getMainLooper())
        @Volatile private var lastRefreshAt = 0L
        @Volatile private var refreshPending = false
        @Volatile private var scheduled = false
        private var scheduledRun: Runnable? = null
        private var pendingRun: Runnable? = null

        @Synchronized
        fun onCfgChanged(ctx: Context) {
            scheduledRun?.let { UI.removeCallbacks(it) }
            pendingRun?.let { UI.removeCallbacks(it) }
            scheduled = false
            refreshPending = false
            refreshNow(ctx)
        }

        @Synchronized
        private fun scheduleNext(ctx: Context) {
            if (scheduled) return
            scheduled = true
            val app = ctx.applicationContext
            val run = Runnable {
                scheduled = false
                refreshNow(app)
            }
            scheduledRun = run
            val periodSec = RefreshCfg.widgetSec(ctx).toLong()
            UI.postDelayed(run, periodSec * 1000L)
        }

        @Synchronized
        fun refreshThrottled(ctx: Context) {
            val throttle = RefreshCfg.throttleMs(ctx).toLong()
            val now = System.currentTimeMillis()
            if (now - lastRefreshAt >= throttle) {
                refreshNow(ctx)
                return
            }
            if (refreshPending) return
            refreshPending = true
            val app = ctx.applicationContext
            val run = Runnable {
                refreshPending = false
                refreshNow(app)
            }
            pendingRun = run
            UI.postDelayed(run, (throttle - (now - lastRefreshAt)).coerceAtLeast(16L))
        }

        fun refreshNow(ctx: Context) {
            lastRefreshAt = System.currentTimeMillis()
            try {
                val mgr = AppWidgetManager.getInstance(ctx)
                val ids = mgr.getAppWidgetIds(ComponentName(ctx, TwsWidget::class.java))
                if (ids.isEmpty()) return
                // 进程重建后，首次状态推送也能恢复定时刷新，无需等待系统 onUpdate。
                scheduleNext(ctx)
                val v = buildViews(ctx)
                for (id in ids) mgr.updateAppWidget(id, v)
            } catch (_: Exception) {
            }
        }

        private fun buildViews(ctx: Context): RemoteViews {
            val g = GaiaClient.peek()
            val p = ctx.getSharedPreferences("tws", Context.MODE_PRIVATE)
            val connected: Boolean
            val status: String
            val batL: Int
            val batR: Int
            val batCase: Int
            val noiseMode: Int
            val ancLevel: Int
            val cached: Boolean
            val caseLive: Boolean
            val liveAnc: Boolean
            val ancHint: String

            if (g != null) {
                val st = g.st
                connected = st.usable
                val rxFresh = st.isRxFresh(background = !g.isAppForeground())
                status = if (st.connected && st.handshakeOk && !st.linkAlive) "链路无响应" else st.statusText
                batL = st.batL
                batR = st.batR
                batCase = st.batCase
                noiseMode = st.noiseMode
                ancLevel = st.ancLevel
                cached = st.cachedBat || !connected || !rxFresh
                caseLive = st.batCaseLive && connected && rxFresh
                liveAnc = rxFresh && st.ancConfirmedAt > 0L && st.ancConfirmedAt >= st.handshakeAt
                ancHint = st.widgetAncHint
            } else {
                connected = false
                status = "未连接"
                batL = p.getInt("cacheBatL", -1)
                batR = p.getInt("cacheBatR", -1)
                batCase = p.getInt("cacheBatCase", -1)
                noiseMode = p.getInt("cacheNoiseMode", -1)
                ancLevel = p.getInt("cacheAncLevel", -1)
                cached = true
                caseLive = false
                liveAnc = false
                ancHint = ""
            }

            val ancKnown = noiseMode == 1 || noiseMode == 2 ||
                (noiseMode == 0 && (ancLevel == 1 || ancLevel == 4))
            val anc = if (ancHint.isNotEmpty()) {
                ancHint
            } else {
                when {
                    noiseMode == 0 && ancLevel == 1 -> "轻度降噪"
                    noiseMode == 0 && ancLevel == 4 -> "均衡降噪"
                    noiseMode == 1 -> "降噪关闭"
                    noiseMode == 2 -> "通透"
                    noiseMode == 0 -> "降噪未知档位"
                    else -> "降噪未知"
                }
            }
            val conn = widgetConnectionText(connected, cached, humanStatus(status))
            val hasCache = batL >= 0 || batR >= 0 || batCase >= 0 || ancKnown
            val suffix = if (cached && !connected && hasCache) "（上次）" else ""
            val fullStatus = "$conn · $anc$suffix"
            val compactStatus = if (ancHint.isNotEmpty()) "$conn · $ancHint" else "$conn$suffix"
            val casePct = pct(batCase)
            val lineBat = batteryLine(batL, batR, caseLive, batCase, casePct)
            val multiBat = "左 ${pct(batL)}\n右 ${pct(batR)}\n盒" +
                "${if (caseLive) " " else if (batCase >= 0) "（上次）" else " "}$casePct"

            val map = linkedMapOf(
                SizeF(110f, 64f) to layout(ctx, R.layout.widget_tws_2x1, compactStatus, lineBat, noiseMode, liveAnc, connected),
                SizeF(250f, 64f) to layout(ctx, R.layout.widget_tws_4x1, fullStatus, lineBat, noiseMode, liveAnc, connected),
                SizeF(110f, 110f) to layout(ctx, R.layout.widget_tws_2x2, fullStatus, multiBat, noiseMode, liveAnc, connected),
                SizeF(250f, 110f) to layout(ctx, R.layout.widget_tws_4x2, fullStatus, lineBat, noiseMode, liveAnc, connected)
            )
            return RemoteViews(map)
        }

        private fun batteryLine(
            batL: Int,
            batR: Int,
            caseLive: Boolean,
            batCase: Int,
            casePct: String
        ): String {
            val caseStr = when {
                caseLive -> "盒 $casePct"
                batCase >= 0 -> "盒(上次)$casePct"
                else -> "盒 --%"
            }
            return "左 ${pct(batL)}  右 ${pct(batR)}  $caseStr"
        }

        private fun humanStatus(raw: String?): String {
            if (raw.isNullOrEmpty()) return "未连接"
            if (raw.startsWith("连接失败")) {
                val m = raw.lowercase(Locale.US)
                return when {
                    m.contains("permission") || m.contains("security") -> "连接失败：没蓝牙权限"
                    m.contains("timeout") || m.contains("timed out") -> "连接超时"
                    m.contains("refused") || m.contains("rejected") -> "连接失败：耳机拒绝"
                    else -> "连接失败"
                }
            }
            if (raw.startsWith("握手状态异常")) return "耳机没正常回应"
            return raw
        }

        private fun layout(
            ctx: Context,
            layoutId: Int,
            status: String,
            battery: String,
            noiseMode: Int,
            liveAnc: Boolean,
            connected: Boolean
        ): RemoteViews {
            val v = RemoteViews(ctx.packageName, layoutId)
            v.setTextViewText(R.id.widget_status, status)
            v.setTextViewText(R.id.widget_battery, battery)
            val btnIds = intArrayOf(R.id.widget_anc_on, R.id.widget_anc_off, R.id.widget_anc_trans)
            val labels = arrayOf("降噪", "关闭", "通透")
            val btnTextColor = ctx.getColor(
                if (liveAnc) android.R.color.system_neutral1_50
                else android.R.color.system_neutral1_400
            )
            for (mode in btnIds.indices) {
                v.setTextViewText(btnIds[mode], labels[mode])
                v.setTextViewTextSize(btnIds[mode], TypedValue.COMPLEX_UNIT_SP, 12f)
                v.setInt(
                    btnIds[mode],
                    "setBackgroundResource",
                    if (liveAnc && noiseMode == mode) R.drawable.widget_btn_selected else R.drawable.widget_btn
                )
                v.setTextColor(btnIds[mode], btnTextColor)
                val desc = widgetAncDescription(labels[mode], connected, liveAnc, selected = noiseMode == mode)
                v.setContentDescription(btnIds[mode], desc)
            }
            val open = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            v.setOnClickPendingIntent(R.id.widget_root, open)
            v.setOnClickPendingIntent(R.id.widget_anc_on, if (connected) ancIntent(ctx, 0) else open)
            v.setOnClickPendingIntent(R.id.widget_anc_off, if (connected) ancIntent(ctx, 1) else open)
            v.setOnClickPendingIntent(R.id.widget_anc_trans, if (connected) ancIntent(ctx, 2) else open)
            return v
        }

        private fun ancIntent(ctx: Context, mode: Int): PendingIntent {
            val i = Intent(ctx, TwsWidget::class.java)
                .setAction(ACTION_SET_ANC)
                .putExtra("mode", mode)
            return PendingIntent.getBroadcast(
                ctx, 10 + mode, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        private fun pct(v: Int): String = if (v in 0..100) "$v%" else "--%"
    }

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val views = buildViews(ctx)
        for (id in ids) mgr.updateAppWidget(id, views)
        scheduleNext(ctx)
    }

    override fun onDisabled(ctx: Context) {
        super.onDisabled(ctx)
        synchronized(Companion) {
            scheduledRun?.let { UI.removeCallbacks(it) }
            pendingRun?.let { UI.removeCallbacks(it) }
            scheduled = false
            refreshPending = false
        }
    }

    override fun onAppWidgetOptionsChanged(
        ctx: Context,
        mgr: AppWidgetManager,
        id: Int,
        options: Bundle
    ) {
        mgr.updateAppWidget(id, buildViews(ctx))
        scheduleNext(ctx)
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (ACTION_SET_ANC != intent.action) return
        val mode = intent.getIntExtra("mode", -1)
        if (mode !in 0..2) return
        val g = GaiaClient.peek()
        if (g != null && g.usable()) {
            // 条目 6：统一走读回确认流程，不乐观伪造当前模式，失败明确展示「切换失败」
            g.requestWidgetAncSwitch(mode)
        } else {
            refreshNow(ctx)
        }
    }
}
