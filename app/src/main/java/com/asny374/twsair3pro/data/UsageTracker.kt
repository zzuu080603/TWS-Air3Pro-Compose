package com.asny374.twsair3pro.data

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 耳机使用记录（本地存储，每台最多 200 次会话 / 500 盒电量采样 / 100 次充电，保留 90 天）。
 * 审计加固：
 * 1. 分档耗电率使用真实「未充电放电时长」disAncMsL/disAncMsR 作分母，杜绝充电/单耳缺失拉低预测耗电率；
 * 2. 内存缓存 sessions/charges/caseSamples 并在读取时自动过滤 90 天过期记录，避免每帧重解析 SharedPreferences；
 * 3. 低电量提醒先校验通知权限与 NotificationManager 再消耗 2 小时冷却；
 * 4. saveCur 节流落盘（值变更或 >=30s 才写），减少后台磁盘写入。
 */
object UsageTracker {
    private const val MAX_SESSIONS = 200
    private const val MAX_SAMPLES = 500
    private const val MAX_CHARGES = 100
    private const val KEEP_MS = 90L * 24 * 3600 * 1000
    private const val MERGE_GAP_MS = 3 * 60 * 1000L
    private const val LOW_REMIND_COOLDOWN = 2 * 3600 * 1000L
    private const val LOW_REMIND_AT = "usageLowRemindAt"
    private const val DEVICE_KEY = "usageDevice"
    private const val BASELINE_END = "usageBaselineEnd"
    private const val HISTORY_PREFIX = "usageByDevice/"
    private val historyFields = listOf("usageSessions", "usageCharges", "usageCaseSamples")

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("tws", Context.MODE_PRIVATE)

    fun enabled(c: Context): Boolean = prefs(c).getBoolean("usageEnabled", true)

    internal fun historyKey(field: String, mac: String): String =
        if (mac.isBlank()) field else "$HISTORY_PREFIX${mac.trim().uppercase(Locale.US)}/$field"

    private fun historyKey(c: Context, field: String): String =
        historyKey(field, prefs(c).getString(DEVICE_KEY, null).orEmpty())

    private val baselineKeys = buildList {
        add(BASELINE_END)
        add("usagePendingChargeFrom")
        add("usagePendingCaseFrom")
        add("usagePendingChargeL")
        add("usagePendingChargeR")
        add("usagePendingChargeCase")
        for (k in 0..2) {
            add("usageChgStart$k")
            add("usageChgFrom$k")
        }
    }

    internal fun removeBaselines(remove: (String) -> Unit) = baselineKeys.forEach(remove)

    private fun SharedPreferences.Editor.resetBaselines() = also { editor ->
        removeBaselines { editor.remove(it) }
    }

    private fun SharedPreferences.Editor.clearCurrentSession() =
        remove("usageCur").remove("usageCurSeen").remove("usageCurSegStart")
            .remove("usageCurAncMode").remove("usageCurAncStart")

    internal fun migrateLegacyHistory(p: SharedPreferences, ed: SharedPreferences.Editor) {
        // 删除配对后可能已无旧设备地址。保留无归属的原始记录，不能将其算到新耳机名下。
        val owner = p.getString("lastMac", null).orEmpty().ifBlank { p.getString("cacheMac", null).orEmpty() }
        if (owner.isBlank()) return
        for (field in historyFields) {
            p.getString(field, null)?.let { ed.putString(historyKey(field, owner), it).remove(field) }
        }
        val lastReminder = p.getLong(LOW_REMIND_AT, 0L)
        if (lastReminder > 0L) ed.putLong(historyKey(LOW_REMIND_AT, owner), lastReminder).remove(LOW_REMIND_AT)
    }

    /** 在新连接的首帧之前切换。先用原设备的键收尾和落盘，再一次性更换统计归属。 */
    @Synchronized
    fun selectDevice(c: Context, deviceMac: String) {
        val mac = deviceMac.trim().uppercase(Locale.US)
        val p = prefs(c)
        val previous = p.getString(DEVICE_KEY, null)
        if (mac.isEmpty() || mac == previous) return
        ensureLoaded(c)
        onDisconnect(c, "切换设备")
        val ed = p.edit()
        if (previous == null) migrateLegacyHistory(p, ed)
        ed.resetBaselines().putString(DEVICE_KEY, mac).apply()
        resetCaches()
    }

    @Synchronized
    fun setEnabled(c: Context, b: Boolean) {
        val ed = prefs(c).edit().putBoolean("usageEnabled", b)
        if (!b) {
            cur = null
            flushCaseSamples(c, System.currentTimeMillis())
            ed.clearCurrentSession().resetBaselines()
        }
        ed.apply()
    }

    data class Session(
        var start: Long = 0L,
        var end: Long = 0L,
        var activeMs: Long = 0L,
        var sL: Int = -1,
        var sR: Int = -1,
        var sCase: Int = -1,
        var eL: Int = -1,
        var eR: Int = -1,
        var eCase: Int = -1,
        val ancMs: LongArray = LongArray(3),
        val dropAncL: IntArray = IntArray(3),
        val dropAncR: IntArray = IntArray(3),
        var disMsL: Long = 0L,
        var disMsR: Long = 0L,
        var dropL: Int = 0,
        var dropR: Int = 0,
        var reason: String = "",
        val disAncMsL: LongArray = LongArray(3), // 各降噪档真实放电时长（排除充电/缺耳/未知/跨档）
        val disAncMsR: LongArray = LongArray(3),
        var eCaseAt: Long = 0L, // 最后一次有效实时盒电量时间戳（防陈旧盒电量误算充电）
        var segStart: Long = 0L,
        var ancSegStart: Long = 0L,
        var ancSegMode: Int = -1,
        var lastL: Int = -1,
        var lastR: Int = -1,
        var lastBatAt: Long = 0L,
        var lastChargeBits: Int = 0,
        // 已完成的活动段，旧版历史没有分段数据。
        val segments: MutableList<Pair<Long, Long>> = mutableListOf()
    ) {
        fun closeSegment(at: Long) {
            if (at <= segStart) return
            segments.add(segStart to at)
            activeMs += at - segStart
        }

        fun activeSince(from: Long, now: Long): Long {
            fun overlap(a: Long, b: Long) = (minOf(b, now) - maxOf(a, from)).coerceAtLeast(0L)
            val recorded = segments.sumOf { (a, b) -> b - a }
            val legacy = (activeMs - recorded).coerceAtLeast(0L)
            val legacyEnd = segments.firstOrNull()?.first ?: if (end == 0L) segStart else end
            return minOf(legacy, overlap(start, legacyEnd)) +
                segments.sumOf { (a, b) -> overlap(a, b) } +
                if (end == 0L) overlap(segStart, now) else 0L
        }

        fun durationMs(now: Long): Long =
            activeMs + if (end == 0L) (now - segStart).coerceAtLeast(0L) else 0L

        fun totalAncMs(mode: Int, now: Long): Long =
            ancMs[mode] + if (end == 0L && ancSegMode == mode && ancSegStart > 0L) {
                (now - ancSegStart).coerceAtLeast(0L)
            } else 0L
    }

    data class Charge(
        val start: Long,
        val end: Long,
        val from: Int,
        val to: Int,
        val what: String,
        val inferred: Boolean
    )

    data class Summary(
        val count: Int = 0,
        val totalMs: Long = 0L,
        val longestMs: Long = 0L,
        val weekMs: Long = 0L,
        val weekCount: Int = 0,
        val ancMs: LongArray = LongArray(3),
        val rateL: Double = -1.0,
        val rateR: Double = -1.0,
        val health: String = "还在学习",
        val anomalies: Int = 0,
        val caseTrend: String = "还没有盒电量记录"
    )

    private var cur: Session? = null
    private var curLoaded = false
    private var lastSaveCurAt = 0L
    private var lastSaveCaseSamplesAt = 0L
    private var caseSamplesDirty = false
    private var cachedSessions: MutableList<Session>? = null
    private var cachedCharges: MutableList<Charge>? = null
    private var cachedCaseSamples: MutableList<LongArray>? = null

    /** 已完成会话的增量耗电聚合缓存（条目 11：避免每帧电量回包整表扫描 sessions）。 */
    private data class CompletedRateAgg(
        var cutoffAt: Long = 0L,
        var disMsL: Long = 0L,
        var dropL: Int = 0,
        var disMsR: Long = 0L,
        var dropR: Int = 0,
        val disAncMsL: LongArray = LongArray(3),
        val dropAncL: IntArray = IntArray(3),
        val disAncMsR: LongArray = LongArray(3),
        val dropAncR: IntArray = IntArray(3)
    )

    private var completedAgg: CompletedRateAgg? = null

    internal const val CASE_BASELINE_FRESH_MS = 30 * 60 * 1000L

    /**
     * 纯函数放电区间记账（条目 11）：
     * - 仅两端均未充电、电量有效且单间隔掉电在 0..20% 范围内时才累加时长 dt 与掉电 d；
     * - 若电量不降反升（d < 0，说明间隔内曾充过电或回弹）或异常跳变（d > 20），dt 与 d 一并丢弃，避免拉低耗电率。
     */
    internal fun recordDischargeInterval(
        s: Session,
        l: Int,
        r: Int,
        chargeBits: Int,
        dt: Long,
        pureAncMode: Boolean
    ) {
        if (dt <= 0L) return
        if (l >= 0 && s.lastL >= 0 && (chargeBits and 1) == 0 && (s.lastChargeBits and 1) == 0) {
            val d = s.lastL - l
            if (d in 0..20) {
                s.disMsL += dt
                if (pureAncMode) s.disAncMsL[s.ancSegMode] += dt
                if (d > 0) {
                    s.dropL += d
                    if (pureAncMode) s.dropAncL[s.ancSegMode] += d
                }
            }
        }
        if (r >= 0 && s.lastR >= 0 && (chargeBits and 2) == 0 && (s.lastChargeBits and 2) == 0) {
            val d = s.lastR - r
            if (d in 0..20) {
                s.disMsR += dt
                if (pureAncMode) s.disAncMsR[s.ancSegMode] += dt
                if (d > 0) {
                    s.dropR += d
                    if (pureAncMode) s.dropAncR[s.ancSegMode] += d
                }
            }
        }
    }

    private fun invalidateCompletedAgg() {
        completedAgg = null
    }

    private fun ensureCompletedAgg(c: Context, now: Long): CompletedRateAgg {
        val existing = completedAgg
        if (existing != null && now - existing.cutoffAt < 60 * 60_000L) {
            return existing
        }
        val list = sessions(c)
        val agg = CompletedRateAgg(cutoffAt = now)
        for (s in list) {
            agg.disMsL += s.disMsL
            agg.dropL += s.dropL
            agg.disMsR += s.disMsR
            agg.dropR += s.dropR
            for (m in 0..2) {
                agg.disAncMsL[m] += s.disAncMsL[m]
                agg.dropAncL[m] += s.dropAncL[m]
                agg.disAncMsR[m] += s.disAncMsR[m]
                agg.dropAncR[m] += s.dropAncR[m]
            }
        }
        completedAgg = agg
        return agg
    }

    /** 仅当断连前 30 分钟内读到过实时盒电量时，才允许将其作为下次盒充电推断基线（条目 11）。 */
    internal fun shouldUseCaseBaseline(eCase: Int, eCaseAt: Long, sessionEnd: Long): Boolean =
        eCase in 0..100 && eCaseAt > 0L && sessionEnd >= eCaseAt && (sessionEnd - eCaseAt) <= CASE_BASELINE_FRESH_MS

    internal fun enc(s: Session): String = buildString {
        append(s.start).append(',').append(s.end).append(',').append(s.activeMs)
            .append(',').append(s.sL).append(',').append(s.sR).append(',').append(s.sCase)
            .append(',').append(s.eL).append(',').append(s.eR).append(',').append(s.eCase)
        for (i in 0..2) append(',').append(s.ancMs[i])
        for (i in 0..2) append(',').append(s.dropAncL[i])
        for (i in 0..2) append(',').append(s.dropAncR[i])
        append(',').append(s.disMsL).append(',').append(s.disMsR)
            .append(',').append(s.dropL).append(',').append(s.dropR)
            .append(',').append(s.reason.replace(',', ' ').replace('\n', ' '))
        for (i in 0..2) append(',').append(s.disAncMsL[i])
        for (i in 0..2) append(',').append(s.disAncMsR[i])
        append(',').append(s.eCaseAt)
        append(',').append(s.segments.joinToString(";") { (a, b) -> "$a:$b" })
    }

    internal fun dec(line: String): Session? = try {
        val p = line.split(",")
        if (p.size < 22) null else Session(
            start = p[0].toLong(),
            end = p[1].toLong(),
            activeMs = p[2].toLong(),
            sL = p[3].trim().toIntOrNull() ?: -1,
            sR = p[4].trim().toIntOrNull() ?: -1,
            sCase = p[5].trim().toIntOrNull() ?: -1,
            eL = p[6].trim().toIntOrNull() ?: -1,
            eR = p[7].trim().toIntOrNull() ?: -1,
            eCase = p[8].trim().toIntOrNull() ?: -1,
            ancMs = longArrayOf(p[9].toLong(), p[10].toLong(), p[11].toLong()),
            dropAncL = intArrayOf(p[12].toInt(), p[13].toInt(), p[14].toInt()),
            dropAncR = intArrayOf(p[15].toInt(), p[16].toInt(), p[17].toInt()),
            disMsL = p[18].toLong(),
            disMsR = p[19].toLong(),
            dropL = p[20].toInt(),
            dropR = p[21].toInt(),
            reason = if (p.size > 22) p[22] else "",
            disAncMsL = if (p.size >= 29) longArrayOf(p[23].toLong(), p[24].toLong(), p[25].toLong()) else LongArray(3),
            disAncMsR = if (p.size >= 29) longArrayOf(p[26].toLong(), p[27].toLong(), p[28].toLong()) else LongArray(3),
        eCaseAt = if (p.size >= 30) p[29].trim().toLongOrNull() ?: 0L else 0L,
        segments = p.getOrNull(30).orEmpty().split(';').mapNotNull { part ->
            val a = part.substringBefore(':').toLongOrNull() ?: return@mapNotNull null
            val b = part.substringAfter(':').toLongOrNull() ?: return@mapNotNull null
            if (b > a) a to b else null
        }.toMutableList()
        )
    } catch (_: Exception) {
        null
    }

    @Synchronized
    fun sessions(c: Context): MutableList<Session> {
        val cutoff = System.currentTimeMillis() - KEEP_MS
        val existing = cachedSessions
        if (existing != null) {
            return existing.filter { it.end == 0L || it.end >= cutoff }.toMutableList()
        }
        val out = mutableListOf<Session>()
        val raw = prefs(c).getString(historyKey(c, "usageSessions"), "").orEmpty()
        for (line in raw.split("\n")) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val s = dec(trimmed)
            if (s != null && (s.end == 0L || s.end >= cutoff)) out.add(s)
        }
        cachedSessions = out
        return out.toMutableList()
    }

    private fun saveSessions(c: Context, list: List<Session>, completed: Session? = null) {
        val cutoff = System.currentTimeMillis() - KEEP_MS
        val keep = list.filter { it.end == 0L || it.end >= cutoff }.takeLast(MAX_SESSIONS)
        cachedSessions = keep.toMutableList()
        invalidateCompletedAgg()
        prefs(c).edit()
            .putString(historyKey(c, "usageSessions"), keep.joinToString("\n") { enc(it) })
            .putLong(BASELINE_END, completed?.end ?: 0L)
            .apply()
    }

    @Synchronized
    fun charges(c: Context): MutableList<Charge> {
        val cutoff = System.currentTimeMillis() - KEEP_MS
        val existing = cachedCharges
        if (existing != null) {
            return existing.filter { it.end >= cutoff }.toMutableList()
        }
        val out = mutableListOf<Charge>()
        val raw = prefs(c).getString(historyKey(c, "usageCharges"), "").orEmpty()
        for (line in raw.split("\n")) {
            val p = line.split(",")
            if (p.size < 6) continue
            try {
                val ch = Charge(
                    start = p[0].toLong(),
                    end = p[1].toLong(),
                    from = p[2].trim().toIntOrNull() ?: -1,
                    to = p[3].trim().toIntOrNull() ?: -1,
                    inferred = p[4] == "1",
                    what = p[5]
                )
                if (ch.end >= cutoff) out.add(ch)
            } catch (_: Exception) {
            }
        }
        cachedCharges = out
        return out.toMutableList()
    }

    private fun addCharge(c: Context, ch: Charge) {
        val list = charges(c)
        list.add(ch)
        val cutoff = System.currentTimeMillis() - KEEP_MS
        val keep = list.filter { it.end >= cutoff }.takeLast(MAX_CHARGES)
        cachedCharges = keep.toMutableList()
        val encoded = keep.joinToString("\n") { x ->
            "${x.start},${x.end},${x.from},${x.to},${if (x.inferred) 1 else 0},${x.what.replace(',', ' ')}"
        }
        prefs(c).edit().putString(historyKey(c, "usageCharges"), encoded).apply()
    }

    @Synchronized
    fun caseSamples(c: Context): MutableList<LongArray> {
        val cutoff = System.currentTimeMillis() - KEEP_MS
        val existing = cachedCaseSamples
        if (existing != null) {
            return existing.filter { it[0] >= cutoff }.toMutableList()
        }
        val out = mutableListOf<LongArray>()
        val raw = prefs(c).getString(historyKey(c, "usageCaseSamples"), "").orEmpty()
        for (line in raw.split("\n")) {
            val p = line.split(",")
            if (p.size == 2) {
                val t = p[0].toLongOrNull()
                val v = p[1].toLongOrNull()
                if (t != null && v != null && t >= cutoff) out.add(longArrayOf(t, v))
            }
        }
        cachedCaseSamples = out
        return out.toMutableList()
    }

    private fun addCaseSample(c: Context, now: Long, v: Int) {
        val list = caseSamples(c)
        val last = list.lastOrNull()
        val valueChanged = last == null || last[1].toInt() != v
        if (!valueChanged && now - last!![0] < 10 * 60 * 1000L) return
        list.add(longArrayOf(now, v.toLong()))
        val cutoff = now - KEEP_MS
        val keep = list.filter { it[0] >= cutoff }.takeLast(MAX_SAMPLES)
        cachedCaseSamples = keep.toMutableList()
        caseSamplesDirty = true
        // 值变化时 15s 节流落盘（首次立即落盘），避免杀进程丢失最近 60s 采样
        if (last == null || (valueChanged && now - lastSaveCaseSamplesAt >= 15_000L) || now - lastSaveCaseSamplesAt >= 30_000L) {
            flushCaseSamples(c, now)
        }
    }

    private fun flushCaseSamples(c: Context, now: Long) {
        if (!caseSamplesDirty) return
        val keep = cachedCaseSamples ?: return
        caseSamplesDirty = false
        lastSaveCaseSamplesAt = now
        prefs(c).edit().putString(historyKey(c, "usageCaseSamples"), keep.joinToString("\n") { "${it[0]},${it[1]}" }).apply()
    }

    private fun saveCur(c: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveCurAt < 30_000L) return
        lastSaveCurAt = now
        if (caseSamplesDirty) flushCaseSamples(c, now)
        val s = cur
        val ed = prefs(c).edit()
        if (s == null) {
            ed.clearCurrentSession().apply()
            return
        }
        ed.putString("usageCur", enc(s))
            .putLong("usageCurSegStart", s.segStart)
            .putInt("usageCurAncMode", s.ancSegMode)
            .putLong("usageCurAncStart", s.ancSegStart)
            .putLong("usageCurSeen", now)
            .apply()
    }

    @Synchronized
    private fun ensureLoaded(c: Context) {
        if (curLoaded) return
        curLoaded = true
        val p = prefs(c)
        val raw = p.getString("usageCur", "").orEmpty()
        if (raw.isEmpty()) return
        val s = dec(raw)
        if (s == null) {
            p.edit().remove("usageCur").apply()
            return
        }
        val seen = p.getLong("usageCurSeen", s.start)
        val segStart = p.getLong("usageCurSegStart", s.start)
        val ancMode = p.getInt("usageCurAncMode", -1)
        val ancStart = p.getLong("usageCurAncStart", 0L)
        s.end = maxOf(s.start, seen)
        s.segStart = maxOf(s.start, segStart)
        s.closeSegment(s.end)
        if (ancMode in 0..2 && ancStart > 0L) {
            s.ancMs[ancMode] += (s.end - maxOf(s.start, ancStart)).coerceAtLeast(0L)
        }
        s.reason = "进程重启收尾"
        val list = sessions(c)
        list.add(s)
        saveSessions(c, list, completed = s)
        p.edit().clearCurrentSession().apply()
    }

    internal fun canMerge(end: Long, now: Long) = end > 0L && now - end in 0L..MERGE_GAP_MS

    // 关闭记录或切换设备后，旧历史仍可查看，但不允许再次合并或据此推断充电。
    internal fun eligibleBaseline(last: Session?, baselineEnd: Long): Boolean =
        baselineEnd > 0L && last?.end == baselineEnd

    @Synchronized
    fun onConnect(c: Context) {
        if (!enabled(c)) return
        ensureLoaded(c)
        val now = System.currentTimeMillis()
        if (cur != null) return
        val list = sessions(c)
        if (eligibleBaseline(list.lastOrNull(), prefs(c).getLong(BASELINE_END, 0L))) {
            val last = list.last()
            if (canMerge(last.end, now)) {
                list.removeAt(list.lastIndex)
                saveSessions(c, list)
                last.end = 0L
                last.reason = ""
                last.segStart = now
                last.ancSegStart = now
                last.ancSegMode = -1
                last.lastBatAt = 0L
                cur = last
                saveCur(c, force = true)
                return
            }
            if (now >= last.end) inferCharge(prefs(c).edit(), last)
            else prefs(c).edit().resetBaselines().apply()
        }
        cur = Session(start = now, segStart = now, ancSegStart = now)
        saveCur(c, force = true)
    }

    internal fun inferCharge(ed: SharedPreferences.Editor, last: Session) {
        // 将基线一次性转为待结算记录，避免短会话未保存时重连再次推断同一次充电。
        ed.remove(BASELINE_END)
            .putLong("usagePendingChargeFrom", last.end)
            .putInt("usagePendingChargeL", last.eL)
            .putInt("usagePendingChargeR", last.eR)
        if (shouldUseCaseBaseline(last.eCase, last.eCaseAt, last.end)) {
            ed.putLong("usagePendingCaseFrom", last.eCaseAt)
                .putInt("usagePendingChargeCase", last.eCase)
        } else {
            // 拒绝陈旧盒电量作为下次充电记录基线（条目 11）
            ed.remove("usagePendingCaseFrom")
                .remove("usagePendingChargeCase")
        }
        ed.apply()
    }

    @Synchronized
    fun onAnc(c: Context, mode: Int) {
        val s = cur ?: return
        if (!enabled(c) || mode !in 0..2) return
        val now = System.currentTimeMillis()
        closeAncSeg(now)
        s.ancSegMode = mode
        s.ancSegStart = now
        saveCur(c, force = true)
    }

    private fun closeAncSeg(now: Long) {
        val s = cur ?: return
        if (s.ancSegMode in 0..2 && s.ancSegStart > 0L) {
            s.ancMs[s.ancSegMode] += (now - s.ancSegStart).coerceAtLeast(0L)
        }
        s.ancSegStart = now
    }

    @Synchronized
    fun onBattery(
        c: Context,
        l: Int,
        r: Int,
        caseBat: Int,
        caseLive: Boolean,
        chargeBits: Int,
        noiseMode: Int
    ) {
        if (!enabled(c)) return
        ensureLoaded(c)
        val now = System.currentTimeMillis()
        if (caseLive && caseBat >= 0) addCaseSample(c, now, caseBat)
        val s = cur ?: return
        if (s.sL < 0 && l >= 0) s.sL = l
        if (s.sR < 0 && r >= 0) s.sR = r
        if (s.sCase < 0 && caseLive && caseBat >= 0) s.sCase = caseBat
        if (l >= 0) s.eL = l
        if (r >= 0) s.eR = r
        if (caseLive && caseBat >= 0) {
            s.eCase = caseBat
            s.eCaseAt = now
        }
        if (s.ancSegMode < 0 && noiseMode in 0..2) {
            s.ancSegMode = noiseMode
            s.ancSegStart = now
        }
        settlePendingCharge(c, l, r, caseBat, caseLive, now)
        if (s.lastBatAt > 0L && now > s.lastBatAt && now - s.lastBatAt <= 10 * 60 * 1000L) {
            val dt = now - s.lastBatAt
            // 仅当整段间隔处于单一已知降噪档位（无跨档切换且非未知档）才计入分档分母，杜绝未知/跨档污染
            val pureAncMode = s.ancSegMode in 0..2 && s.ancSegStart <= s.lastBatAt
            recordDischargeInterval(s, l, r, chargeBits, dt, pureAncMode)
        }
        trackChargeBits(c, chargeBits, l, r, if (caseLive) caseBat else -1, caseLive, now)
        s.lastL = l
        s.lastR = r
        s.lastBatAt = now
        s.lastChargeBits = observedBits(s.lastChargeBits, chargeBits, caseLive)
        // 正常电量帧严格节流落盘（>=30s 一次），不在每帧写 SharedPreferences
        saveCur(c, force = false)
        maybeLowRemind(c, l, r, chargeBits, noiseMode, now)
    }

    internal fun observedBits(previous: Int, bits: Int, caseLive: Boolean): Int =
        if (caseLive) bits else (bits and 3) or (previous and 4)

    internal fun settleEars(p: SharedPreferences, l: Int, r: Int, now: Long): List<Charge> {
        val from = p.getLong("usagePendingChargeFrom", 0L)
        if (from <= 0L) return emptyList()
        val ed = p.edit()
        val result = mutableListOf<Charge>()
        fun settle(key: String, label: String, level: Int): Boolean {
            val old = p.getInt(key, -1)
            if (old !in 0..100) return true
            if (level !in 0..100) return false
            ed.remove(key)
            if (now >= from && level - old >= 3) {
                result.add(Charge(from, now, old, level, label, inferred = true))
            }
            return true
        }
        val leftDone = settle("usagePendingChargeL", "左耳（盒内）", l)
        val rightDone = settle("usagePendingChargeR", "右耳（盒内）", r)
        if (leftDone && rightDone) ed.remove("usagePendingChargeFrom")
        ed.apply()
        return result
    }

    private fun settlePendingCharge(
        c: Context,
        l: Int,
        r: Int,
        caseBat: Int,
        caseLive: Boolean,
        now: Long
    ) {
        val p = prefs(c)
        settleEars(p, l, r, now).forEach { addCharge(c, it) }
        val fromCase = p.getLong("usagePendingCaseFrom", 0L)
        if (fromCase <= 0L || !caseLive || caseBat !in 0..100) return
        val ed = p.edit()
        val pCase = p.getInt("usagePendingChargeCase", -1)
        ed.remove("usagePendingCaseFrom").remove("usagePendingChargeCase")
        if (pCase >= 0 && caseBat - pCase >= 5) {
            addCharge(
                c,
                Charge(
                    start = fromCase,
                    end = now,
                    from = pCase,
                    to = caseBat,
                    what = "充电盒",
                    inferred = true
                )
            )
        }
        ed.apply()
    }

    private fun trackChargeBits(c: Context, bits: Int, l: Int, r: Int, caseBat: Int, caseLive: Boolean, now: Long) {
        val prev = cur?.lastChargeBits ?: 0
        val names = arrayOf("左耳", "右耳", "充电盒")
        val bats = intArrayOf(l, r, caseBat)
        val p = prefs(c)
        var ed: SharedPreferences.Editor? = null
        for (k in 0..2) {
            if (k == 2 && !caseLive) continue // 盒电量非实时（耳机离盒）时不结算或新建盒充电记录
            val was = (prev and (1 shl k)) != 0
            val isChg = (bits and (1 shl k)) != 0
            val key = "usageChgStart$k"
            val keyFrom = "usageChgFrom$k"
            if (isChg && !was && bats[k] >= 0) {
                if (ed == null) ed = p.edit()
                ed.putLong(key, now).putInt(keyFrom, bats[k])
            } else if (!isChg && was) {
                val st = p.getLong(key, 0L)
                val from = p.getInt(keyFrom, -1)
                if (ed == null) ed = p.edit()
                ed.remove(key).remove(keyFrom)
                if (st > 0L && bats[k] >= 0 && from >= 0 && bats[k] > from) {
                    addCharge(c, Charge(st, now, from, bats[k], names[k], inferred = false))
                }
            }
        }
        ed?.apply()
    }

    @Synchronized
    fun onDisconnect(c: Context, reason: String?) {
        val now = System.currentTimeMillis()
        flushCaseSamples(c, now)
        val s = cur ?: return
        closeAncSeg(now)
        s.closeSegment(now)
        s.end = now
        s.reason = reason.orEmpty()
        val keep = enabled(c) && (s.activeMs >= 60 * 1000L || s.dropL + s.dropR > 0)
        if (keep) {
            val list = sessions(c)
            list.add(s)
            saveSessions(c, list, completed = s)
        }
        cur = null
        saveCur(c, force = true)
    }

    @Synchronized
    fun current(c: Context): Session? {
        ensureLoaded(c)
        return cur
    }

    /** 纯函数计算耗电率（方便单测）：分档采用真实放电分母 disAncMsL/R，不含充电/缺耳时段。 */
    internal fun computeRatePerHour(all: List<Session>, left: Boolean, mode: Int): Double {
        var ms = 0L
        var drop = 0
        for (s in all) {
            if (mode in 0..2) {
                ms += if (left) s.disAncMsL[mode] else s.disAncMsR[mode]
                drop += if (left) s.dropAncL[mode] else s.dropAncR[mode]
            } else {
                ms += if (left) s.disMsL else s.disMsR
                drop += if (left) s.dropL else s.dropR
            }
        }
        if (mode in 0..2) {
            if (drop < 3 || ms < 20 * 60 * 1000L) return -1.0
        } else {
            if (drop < 2 || ms < 15 * 60 * 1000L) return -1.0
        }
        val rate = drop * 3600000.0 / ms
        return if (rate > 0.5 && rate < 60.0) rate else -1.0
    }

    @Synchronized
    fun ratePerHour(c: Context, left: Boolean, mode: Int): Double {
        val agg = ensureCompletedAgg(c, System.currentTimeMillis())
        val sCur = cur
        val ms: Long
        val drop: Int
        if (mode in 0..2) {
            ms = (if (left) agg.disAncMsL[mode] else agg.disAncMsR[mode]) +
                (if (sCur != null) (if (left) sCur.disAncMsL[mode] else sCur.disAncMsR[mode]) else 0L)
            drop = (if (left) agg.dropAncL[mode] else agg.dropAncR[mode]) +
                (if (sCur != null) (if (left) sCur.dropAncL[mode] else sCur.dropAncR[mode]) else 0)
            if (drop < 3 || ms < 20 * 60 * 1000L) return -1.0
        } else {
            ms = (if (left) agg.disMsL else agg.disMsR) +
                (if (sCur != null) (if (left) sCur.disMsL else sCur.disMsR) else 0L)
            drop = (if (left) agg.dropL else agg.dropR) +
                (if (sCur != null) (if (left) sCur.dropL else sCur.dropR) else 0)
            if (drop < 2 || ms < 15 * 60 * 1000L) return -1.0
        }
        val rate = drop * 3600000.0 / ms
        return if (rate > 0.5 && rate < 60.0) rate else -1.0
    }

    @Synchronized
    fun predictMinutes(c: Context, l: Int, r: Int, mode: Int): Int {
        var best = -1
        val bats = intArrayOf(l, r)
        for (k in 0..1) {
            if (bats[k] < 0) continue
            var rate = if (mode in 0..2) ratePerHour(c, k == 0, mode) else -1.0
            if (rate < 0) rate = ratePerHour(c, k == 0, -1)
            if (rate < 0) rate = ratePerHour(c, k != 0, -1)
            if (rate < 0) continue
            val mins = (bats[k] / rate * 60.0).roundToInt()
            if (best < 0 || mins < best) best = mins
        }
        return best
    }

    private fun maybeLowRemind(c: Context, l: Int, r: Int, bits: Int, mode: Int, now: Long) {
        if ((bits and 3) != 0) return
        val minBat = minOf(if (l < 0) 101 else l, if (r < 0) 101 else r)
        if (minBat > 100) return
        val mins = predictMinutes(c, l, r, mode)
        val low = minBat <= 20 || (mins in 0..30)
        if (!low) return
        val reminderKey = historyKey(c, LOW_REMIND_AT)
        val last = prefs(c).getLong(reminderKey, 0L)
        if (now - last < LOW_REMIND_COOLDOWN) return
        try {
            // 先校验通知权限与服务可用性，再写入冷却时间戳，避免无权限时白白消耗冷却
            if (Build.VERSION.SDK_INT >= 33 &&
                c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val nm = c.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel("usage_low", "耳机低电量", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val text = "耳机电量 $minBat%" +
                (if (mins >= 0) "，预计还能用 ${fmtDur(mins * 60000L)}" else "") +
                "，记得充电"
            val n = Notification.Builder(c, "usage_low")
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle("耳机快没电了")
                .setContentText(text)
                .setAutoCancel(true)
                .build()
            nm.notify(7301, n)
            prefs(c).edit().putLong(reminderKey, now).apply()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun summary(c: Context): Summary {
        ensureLoaded(c)
        val all = sessions(c)
        val now = System.currentTimeMillis()
        val weekFrom = now - 7L * 24 * 3600 * 1000
        val withCur = all.toMutableList()
        cur?.let { withCur.add(it) }

        var totalMs = 0L
        var longestMs = 0L
        var weekMs = 0L
        var weekCount = 0
        val ancMs = LongArray(3)
        for (x in withCur) {
            val dur = x.durationMs(now)
            for (k in 0..2) ancMs[k] += x.totalAncMs(k, now)
            totalMs += dur
            if (dur > longestMs) longestMs = dur
            val overlap = x.activeSince(weekFrom, now)
            if (overlap > 0L) {
                weekMs += overlap
                weekCount++
            }
        }
        return Summary(
            count = withCur.size,
            totalMs = totalMs,
            longestMs = longestMs,
            weekMs = weekMs,
            weekCount = weekCount,
            ancMs = ancMs,
            rateL = computeRatePerHour(withCur, true, -1),
            rateR = computeRatePerHour(withCur, false, -1),
            health = healthText(all),
            anomalies = anomalyCount(all),
            caseTrend = caseTrendText(c)
        )
    }

    fun sessionRate(x: Session): Double {
        val rL = if (x.disMsL >= 15 * 60 * 1000L && x.dropL >= 2) x.dropL * 3600000.0 / x.disMsL else -1.0
        val rR = if (x.disMsR >= 15 * 60 * 1000L && x.dropR >= 2) x.dropR * 3600000.0 / x.disMsR else -1.0
        return maxOf(rL, rR)
    }

    private fun anomalyCount(all: List<Session>): Int {
        val rates = all.mapNotNull { sessionRate(it).takeIf { r -> r > 0 } }.sorted()
        if (rates.size < 4) return 0
        val median = rates[rates.size / 2]
        return all.count { x ->
            val r = sessionRate(x)
            r > median * 1.8 && x.dropL + x.dropR >= 5
        }
    }

    private fun healthText(all: List<Session>): String {
        val rates = all.mapNotNull { sessionRate(it).takeIf { r -> r > 0 } }
        if (rates.size < 6) return "还在学习（有效记录 ${rates.size}/6 次）"
        val oldR = (rates[0] + rates[1] + rates[2]) / 3.0
        val n = rates.size
        val newR = (rates[n - 1] + rates[n - 2] + rates[n - 3]) / 3.0
        val pct = (oldR / newR * 100.0).roundToInt().coerceIn(40, 110)
        return "续航约为刚记录时的 $pct%"
    }

    private fun caseTrendText(c: Context): String {
        val pts = caseSamples(c)
        if (pts.isEmpty()) return "还没有盒电量记录（耳机在盒里时才能读到）"
        val from = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        var min = 101
        var max = -1
        var last = -1
        var cnt = 0
        for (p in pts) {
            last = p[1].toInt()
            if (p[0] >= from) {
                cnt++
                min = minOf(min, last)
                max = maxOf(max, last)
            }
        }
        return if (cnt == 0) "最近记录 $last%（7 天内无新记录）"
        else "最近 $last%，7 天内 $min%–$max%（$cnt 个采样）"
    }

    private fun resetCaches() {
        cur = null
        cachedSessions = null
        cachedCharges = null
        cachedCaseSamples = null
        lastSaveCurAt = 0L
        lastSaveCaseSamplesAt = 0L
        caseSamplesDirty = false
        invalidateCompletedAgg()
    }

    @Synchronized
    fun clearAll(c: Context) {
        resetCaches()
        val p = prefs(c)
        val ed = p.edit()
        p.all.keys.filter { it.startsWith(HISTORY_PREFIX) || it in historyFields }.forEach { ed.remove(it) }
        ed.clearCurrentSession().resetBaselines().remove(LOW_REMIND_AT).apply()
    }

    fun fmtDur(ms: Long): String {
        val m = ms / 60000
        if (m < 60) return "$m 分钟"
        val h = m / 60
        val rem = m % 60
        return if (rem > 0) "$h 小时 $rem 分" else "$h 小时"
    }

    fun fmtTime(t: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(t))

    fun ancName(mode: Int): String = when (mode) {
        0 -> "降噪"
        1 -> "关闭"
        2 -> "通透"
        else -> "未知"
    }

    private fun bat(v: Int): String = if (v < 0) "" else v.toString()

    private fun csvCell(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n')) {
            "\"${s.replace("\"", "\"\"")}\""
        } else s

    @Synchronized
    fun exportCsv(c: Context): String {
        ensureLoaded(c)
        val now = System.currentTimeMillis()
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        val all = sessions(c)
        cur?.let { all.add(it) }
        return buildString {
            appendLine("开始时间,结束时间,时长分钟,左起%,右起%,盒起%,左止%,右止%,盒止%,降噪分钟,关闭分钟,通透分钟,左掉电%,右掉电%,耗电率%/时,结束原因")
            for (s in all) {
                val rate = sessionRate(s)
                append(f.format(Date(s.start))).append(',')
                    .append(if (s.end == 0L) "进行中" else f.format(Date(s.end))).append(',')
                    .append(s.durationMs(now) / 60000).append(',')
                    .append(bat(s.sL)).append(',').append(bat(s.sR)).append(',').append(bat(s.sCase)).append(',')
                    .append(bat(s.eL)).append(',').append(bat(s.eR)).append(',').append(bat(s.eCase)).append(',')
                    .append(s.totalAncMs(0, now) / 60000).append(',')
                    .append(s.totalAncMs(1, now) / 60000).append(',')
                    .append(s.totalAncMs(2, now) / 60000).append(',')
                    .append(s.dropL).append(',').append(s.dropR).append(',')
                    .append(if (rate < 0) "" else String.format(Locale.US, "%.1f", rate)).append(',')
                    .append(csvCell(s.reason)).append('\n')
            }
            appendLine("\n充电记录\n开始,结束,对象,从%,到%,推断")
            for (ch in charges(c)) {
                append(f.format(Date(ch.start))).append(',')
                    .append(f.format(Date(ch.end))).append(',')
                    .append(csvCell(ch.what)).append(',')
                    .append(bat(ch.from)).append(',').append(bat(ch.to)).append(',')
                    .append(if (ch.inferred) "是" else "否").append('\n')
            }
        }
    }
}
