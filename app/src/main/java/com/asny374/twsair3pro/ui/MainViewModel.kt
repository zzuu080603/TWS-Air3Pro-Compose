package com.asny374.twsair3pro.ui

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.asny374.twsair3pro.bluetooth.ConnService
import com.asny374.twsair3pro.bluetooth.DualDevice
import com.asny374.twsair3pro.bluetooth.FindStopSequence
import com.asny374.twsair3pro.bluetooth.GaiaClient
import com.asny374.twsair3pro.bluetooth.GaiaResponse
import com.asny374.twsair3pro.bluetooth.GaiaSendFailure
import com.asny374.twsair3pro.bluetooth.GaiaState
import com.asny374.twsair3pro.bluetooth.OpIdentityRegistry
import com.asny374.twsair3pro.bluetooth.RefreshTracker
import com.asny374.twsair3pro.data.PrivacyMask
import com.asny374.twsair3pro.data.RefreshCfg
import com.asny374.twsair3pro.data.UsageTracker
import com.asny374.twsair3pro.widget.TwsWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.Locale

data class SnackbarMessage(
    val text: String,
    val isError: Boolean
)

data class MainUiState(
    val tab: Int = 0, // 0耳机 1控制 2统计 3设置 4日志(仅开发者)
    val controlSubTab: Int = 0, // 控制页子分栏：0手势 1功能与双连
    val themeMode: Int = 2,
    val dynamicColor: Boolean = true,
    val animEnabled: Boolean = true,
    val devMode: Boolean = false,
    val devEntryRevealed: Boolean = false,
    val logEnabled: Boolean = false,
    val fgService: Boolean = true,
    val framePolicy: Int = 0,
    val pendingKeys: Set<String> = emptySet(),
    val dualPendingMac: String = "",
    val dualPendingAction: String = "",
    val findTarget: Int = -1,
    val redactLog: Boolean = true,
    val showSpamLog: Boolean = false,
    val feedbackText: String = "",
    val feedbackIsError: Boolean = false,
    val logVersion: Int = 0,
    val statsVersion: Int = 0
)

@SuppressLint("MissingPermission")
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app: Context = application.applicationContext
    private val prefs = app.getSharedPreferences("tws", Context.MODE_PRIVATE)
    val gaia: GaiaClient = GaiaClient.get(app)
    val gaiaState: StateFlow<GaiaState> = gaia.state

    private val _uiState = MutableStateFlow(
        MainUiState(
            themeMode = prefs.getInt("themeMode", 2),
            dynamicColor = prefs.getBoolean("dynamicColor", true),
            animEnabled = prefs.getBoolean("anim", true),
            devMode = gaia.devMode(),
            logEnabled = gaia.logEnabled(),
            fgService = gaia.fgService(),
            framePolicy = gaia.framePolicy()
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _snackbar = MutableSharedFlow<SnackbarMessage>(extraBufferCapacity = 16)
    val snackbar: SharedFlow<SnackbarMessage> = _snackbar.asSharedFlow()

    private data class PendingOp(
        val key: String,
        val label: String,
        val successText: String,
        val ackCmd: Int,
        val confirmCmds: IntArray,
        val checker: (() -> Boolean)?,
        val rollback: (() -> Unit)?,
        val gen: Int,
        val timeoutMs: Long = 2500L,
        val startedAt: Long = System.currentTimeMillis(),
        val ackFailureOnly: Boolean = true,
        val onSuccess: (() -> Unit)? = null,
        val refreshTracker: RefreshTracker? = null,
        val findStop: FindStopSequence? = null,
        var opId: Long = 0L,
        var ackReceived: Boolean = false,
        var readbackReceived: Boolean = false,
        var timeoutJob: Job? = null
    )

    private val opRegistry = OpIdentityRegistry<PendingOp>()
    private var prevConnected = gaia.st.usable
    private var lastFgsBucket = 0 // 0=停 1=连接中 2=已连接 3=等待重连
    private var lastStatsSig = ""
    private var lastResumeLazyAt = 0L
    private var userConnectPending = false
    private var fgsFailNotified = false

    private var devTapCount = 0
    private var devTapLastAt = 0L
    private var feedbackJob: Job? = null

    private var lastFindClickAt = 0L
    private var findDeadline: FindDeadline? = null
    private var findAutoStopJob: Job? = null
    private var pendingDisconnectJob: Job? = null

    init {
        viewModelScope.launch {
            gaia.state.collect { st -> onGaiaStateChanged(st) }
        }
        viewModelScope.launch {
            gaia.responses.collect { resp -> onGaiaResponse(resp) }
        }
        viewModelScope.launch {
            gaia.sendFailures.collect { fail -> onGaiaSendFailure(fail) }
        }
        viewModelScope.launch {
            gaia.logEvents.collect {
                _uiState.update { it.copy(logVersion = it.logVersion + 1) }
            }
        }
    }

    private fun onGaiaSendFailure(fail: GaiaSendFailure) {
        val entries = opRegistry.entries()
        if (entries.isEmpty()) return
        for ((_, _, op) in entries) {
            if (op.gen != fail.gen) continue
            if (fail.at < op.startedAt) continue
            // 刷新和停铃逐帧等待写出结果。全局错误流不含操作和子命令身份，不能据此判定某一项失败。
            if (op.refreshTracker != null || op.findStop != null) continue
            val matches = op.ackCmd == fail.cmd ||
                fail.cmd in op.confirmCmds ||
                (fail.cmd == 305 && (op.ackCmd == 3055 || op.ackCmd == 3056))
            if (matches) {
                failOp(op, "${op.label}失败：${fail.reason}")
            }
        }
    }

    private fun onGaiaStateChanged(st: GaiaState) {
        if (!st.usable) {
            if (opRegistry.keys().isNotEmpty()) failAllPending()
            findAutoStopJob?.cancel()
            _uiState.update { it.copy(findTarget = -1) }
        }

        if (st.usable && !prevConnected) {
            showFeedback("已连接", toastToo = userConnectPending)
            userConnectPending = false
            lazyLoad(_uiState.value.tab)
            resumeFindTimer()
        } else if (!st.connected && userConnectPending && prevConnected) {
            userConnectPending = false
        } else if (!st.connected && !st.connecting && !st.reconnecting &&
            userConnectPending && st.statusText.startsWith("连接失败")
        ) {
            showFeedback(humanStatus(st.statusText), toastToo = true)
            userConnectPending = false
        }
        prevConnected = st.usable

        if (st.fgFailed && !fgsFailNotified) {
            fgsFailNotified = true
            showFeedback("保活服务没能启动，退到后台连接可能被系统断开", toastToo = true)
        }
        if (!st.fgFailed) fgsFailNotified = false

        // 仅在保活通知状态桶变化时更新前台服务，避免每帧电量回包刷 IPC，同时保证重连文案同步更新
        val fgsBucket = when {
            !gaia.fgService() -> 0
            st.usable -> 2
            st.connecting -> 1
            st.reconnecting -> 3
            else -> 0
        }
        if (fgsBucket != 0 && fgsBucket != lastFgsBucket) {
            lastFgsBucket = fgsBucket
            if (!gaia.ensureForegroundService("状态切换($fgsBucket)")) {
                if (!fgsFailNotified) {
                    fgsFailNotified = true
                    showFeedback("保活服务没能启动，退到后台连接可能被系统断开", toastToo = true)
                }
            } else {
                fgsFailNotified = false
            }
        } else if (fgsBucket == 0 && lastFgsBucket != 0) {
            lastFgsBucket = 0
            if (!st.connected && !st.connecting && !st.reconnecting) {
                gaia.stopForegroundService()
            }
        }

        // 仅当统计相关的字段变化时才递增 statsVersion，避免每帧无意义重建统计页
        val statsSig = "${st.usable}|${st.batL}|${st.batR}|${st.batCase}|${st.batCaseLive}|${st.chargeBits}|${st.noiseMode}|${st.ancLevel}"
        if (statsSig != lastStatsSig) {
            lastStatsSig = statsSig
            _uiState.update { it.copy(statsVersion = it.statsVersion + 1) }
        }
    }

    private fun onGaiaResponse(resp: GaiaResponse) {
        val entries = opRegistry.entries()
        if (entries.isEmpty()) return
        for ((_, _, op) in entries) {
            if (op.gen != gaia.gen() || resp.gen != op.gen) continue
            // 丢弃发命令前就已到达的旧回包，防假确认
            if (resp.receivedAt < op.startedAt) continue

            val tracker = op.refreshTracker
            if (tracker != null) {
                if (resp.cmd !in op.confirmCmds || !resp.isResp) continue
                tracker.onResponse(resp.cmd, resp.subCmd, resp.isResp, resp.status, resp.receivedAt)
                updateRefresh(op, tracker)
                continue
            }
            if (op.findStop != null) {
                if (op.findStop.confirms(resp)) succeedOp(op)
                continue
            }

            // 修复：cmd 305 若返回 1 字节短失败包（无子类型），同时匹配 long / triple
            val isShort305Fail = resp.isResp && resp.cmd == 305 && resp.status != 0 &&
                (op.ackCmd == 3055 || op.ackCmd == 3056)

            if ((resp.isResp && resp.cmd == op.ackCmd) || isShort305Fail) {
                if (resp.status != 0) {
                    val detail = if (gaia.devMode()) "（状态字 ${resp.status}）" else ""
                    failOp(op, "${op.label}失败：耳机拒绝了，没生效，再试一次$detail")
                    continue
                }
                op.ackReceived = true
                if (!op.ackFailureOnly) {
                    succeedOp(op)
                    continue
                }
            }
            if (resp.isResp && resp.status != 0) continue
            if (op.checker != null && resp.cmd in op.confirmCmds) {
                op.readbackReceived = true
                if (op.checker.invoke()) {
                    succeedOp(op)
                }
            }
        }
    }

    fun setTab(newTab: Int) {
        val safe = if (newTab == 4 && !gaia.devMode()) 3 else newTab.coerceIn(0, 4)
        _uiState.update { it.copy(tab = safe) }
        lazyLoad(safe)
    }

    fun setControlSubTab(sub: Int) {
        _uiState.update { it.copy(controlSubTab = sub.coerceIn(0, 1)) }
    }

    fun onSettingsNavTapped() {
        setTab(3)
        val cur = _uiState.value
        if (!cur.devMode && !cur.devEntryRevealed) {
            val now = System.currentTimeMillis()
            if (now - devTapLastAt > 2000L) devTapCount = 0
            devTapLastAt = now
            devTapCount++
            if (devTapCount >= 5) {
                devTapCount = 0
                _uiState.update { it.copy(devEntryRevealed = true) }
                showFeedback("开发者模式开关已出现", toastToo = true)
            } else if (devTapCount >= 2) {
                showFeedback("再点 ${5 - devTapCount} 次开启开发者模式开关", toastToo = true)
            }
        }
    }

    fun onForegroundChanged(fg: Boolean) {
        gaia.setForeground(fg)
        if (fg) {
            val now = System.currentTimeMillis()
            if (now - lastResumeLazyAt >= 3000L) {
                lastResumeLazyAt = now
                lazyLoad(_uiState.value.tab)
            }
            resumeFindTimer()
        }
    }

    fun onActivityFinishing() {
        finishFindAndDisconnect(manual = false, keepConnected = gaia.fgService())
    }

    fun autoConnectLast(hasBtPerm: Boolean) {
        if (!hasBtPerm) return
        // 条目 1：统一走 GaiaClient.requestAutoConnect，严格受重连预算与 1 小时频控约束，杜绝绕过预算
        gaia.requestAutoConnect("启动自动连接", allowCooldownRelease = true)
    }

    fun adapter(): BluetoothAdapter? =
        app.getSystemService(BluetoothManager::class.java)?.adapter

    fun connectDevice(dev: BluetoothDevice, byUser: Boolean) {
        userConnectPending = byUser
        showFeedback("正在连接…", toastToo = false)
        gaia.connect(dev, byUser)
    }

    fun reconnectLast(): Boolean {
        val ad = adapter() ?: run {
            showFeedback("这台手机没有蓝牙，无法连接", toastToo = true)
            return false
        }
        if (!ad.isEnabled) {
            showFeedback("蓝牙没开，先打开蓝牙", toastToo = true)
            return false
        }
        if (gaia.lastMac().isEmpty()) {
            showFeedback("没有上次耳机记录，请在首页选择耳机连接", toastToo = true)
            return false
        }
        try {
            val last = ad.getRemoteDevice(gaia.lastMac())
            if (last.bondState != BluetoothDevice.BOND_BONDED) {
                showFeedback("上次耳机配对已被删除，请在系统蓝牙里重新配对", toastToo = true)
                return false
            }
        } catch (_: Exception) {
        }
        userConnectPending = true
        showFeedback("正在连接…", toastToo = false)
        if (!gaia.reconnect()) {
            userConnectPending = false
            showFeedback("上次耳机暂时连不上，确认耳机在附近、盒盖打开，再试一次", toastToo = true)
            return false
        }
        return true
    }

    fun disconnectByUser() {
        finishFindAndDisconnect(manual = true, keepConnected = false)
    }

    private fun finishFindAndDisconnect(manual: Boolean, keepConnected: Boolean) {
        if (pendingDisconnectJob?.isActive == true) return
        val gen = gaia.gen()
        val st = gaia.st
        if (manual && !st.connected && !st.connecting && !st.reconnecting) {
            showFeedback("当前未连接", toastToo = false)
            return
        }
        if (manual && !gaia.prepareManualDisconnect(gen)) return
        userConnectPending = false
        val pendingFind = removePending("find")
        val ringing = st.usable && (pendingFind != null || _uiState.value.findTarget in listOf(2, 4) ||
            st.findState in listOf(1, 2, 4))
        clearFindState()
        if (keepConnected && !ringing) return
        // Activity 销毁时 viewModelScope 随即取消，断开收尾由保持连接的 GaiaClient 托管。
        pendingDisconnectJob = gaia.launchDisconnect {
            var prefix = ""
            if (ringing) {
                if (manual) showFeedback("正在停止响铃并断开…", toastToo = false)
                if (writeFindStop(FindStopSequence(), gen).isFailure) {
                    prefix = "停止响铃发送失败，"
                    gaia.log("断开前停铃未全部写出")
                }
            }
            if (keepConnected || gaia.gen() != gen) return@launchDisconnect
            if (!manual) {
                // 正常退出不设置手动断开锁，保留下次启动自动连接。
                withContext(Dispatchers.IO) { gaia.disconnectQuiet("应用退出", expectedGen = gen) }
                return@launchDisconnect
            }
            val discRes = gaia.disconnectManualAwait(1500L, expectedGen = gen)
            lastFgsBucket = 0
            if (discRes.isSuccess) {
                showFeedback("${prefix}已断开", toastToo = true)
            } else {
                showFeedback("${prefix}断开未完全确认，请重试", toastToo = true)
            }
        }
    }

    fun lazyLoad(t: Int) {
        if (!gaia.usable()) return
        when (t) {
            0 -> {
                // 首页需要入耳检测与低延迟快捷状态
                gaia.send(515)
                gaia.send(593)
            }
            1 -> {
                // 控制页：手势 + 功能 + 双连
                gaia.send(514)
                gaia.send(561, 5)
                gaia.send(561, 6)
                gaia.send(515)
                gaia.send(523)
                gaia.send(593)
                gaia.send(594)
                if (gaia.devMode()) {
                    gaia.send(595)
                    gaia.send(516)
                    gaia.send(517)
                }
                gaia.send(544)
                gaia.send(608)
                gaia.send(588)
                gaia.send(585)
                if (gaia.devMode()) {
                    gaia.send(539)
                    gaia.send(533)
                    gaia.send(541)
                }
            }
        }
    }

    private fun runRefreshOp(
        key: String,
        label: String,
        required: Set<Int>,
        optional: Set<Int> = emptySet()
    ) {
        val tracker = RefreshTracker(required, optionalTokens = optional)
        val op = beginOp(
            key = key,
            doingText = "正在刷新$label…",
            successText = "${label}已刷新",
            ackCmd = -1,
            confirmCmds = tracker.tokens.map { RefreshTracker.commandFor(it) }.distinct().toIntArray(),
            checker = null,
            rollback = null,
            timeoutMs = 3500L,
            ackFailureOnly = true,
            refreshTracker = tracker
        ) ?: return
        viewModelScope.launch {
            for (token in tracker.tokens) {
                if (!isOpActive(op) || gaia.gen() != op.gen) return@launch
                val cmd = RefreshTracker.commandFor(token)
                val payload = if (cmd == 561) byteArrayOf((token % 10).toByte()) else byteArrayOf()
                val result = gaia.sendAwaitWrite(27, cmd, payload, forceQuery = true, expectedGen = op.gen) {
                    tracker.onWritten(token, System.currentTimeMillis())
                }
                if (result.isFailure) tracker.markWriteFailed(token)
            }
            if (!isOpActive(op) || gaia.gen() != op.gen) return@launch
            tracker.onWritesFinished(SystemClock.elapsedRealtime())
            armOpTimeout(op)
            updateRefresh(op, tracker)
        }
    }

    private fun updateRefresh(op: PendingOp, tracker: RefreshTracker) {
        val delayMs = tracker.settleDelayMs(SystemClock.elapsedRealtime()) ?: return
        if (delayMs == 0L) finishRefresh(op, tracker) else scheduleOpTimeout(op, delayMs)
    }

    private fun finishRefresh(op: PendingOp, tracker: RefreshTracker) {
        if (op.gen != gaia.gen()) {
            failOp(op, "${op.label}失败：连接已切换")
            return
        }
        when (val result = tracker.evaluateTimeout()) {
            RefreshTracker.Outcome.Complete -> succeedOp(op)
            is RefreshTracker.Outcome.ExtensionsMissing -> {
                val detail = when {
                    result.failedWrites.isNotEmpty() -> "部分扩展项未写出"
                    result.unanswered.isNotEmpty() -> "部分扩展项未返回"
                    else -> "设备未提供部分扩展项"
                }
                succeedOp(op, "${op.successText}（$detail）")
            }
            is RefreshTracker.Outcome.Incomplete -> {
                val detail = when {
                    result.failedWrites.isNotEmpty() -> "核心查询未写出"
                    result.rejected.isNotEmpty() -> "设备拒绝了核心查询"
                    else -> "${result.missing.size}/${tracker.requiredTokens.size} 项核心查询未响应"
                }
                val status = if (result.received.isEmpty()) "失败" else "部分失败"
                failOp(op, "${op.label}$status：$detail")
            }
        }
    }

    fun refreshBattery() {
        runRefreshOp("ref_bat", "电量", required = setOf(519), optional = setOf(525))
    }

    fun refreshNoise() {
        runRefreshOp("ref_anc", "降噪状态", required = setOf(560))
    }

    fun refreshGestures() {
        runRefreshOp("ref_gest", "手势配置", required = setOf(514, 5615, 5616))
    }

    fun refreshQuickToggles() {
        runRefreshOp("ref_quick", "快捷开关", required = setOf(515, 593))
    }

    fun refreshFeatures() {
        // 对应「佩戴与播放」的四个常规开关。查找状态和开发者开关属于扩展查询。
        runRefreshOp(
            "ref_feat", "功能状态", required = setOf(515, 523, 593, 594),
            optional = if (gaia.devMode()) setOf(544, 595, 516, 517) else setOf(544)
        )
    }

    fun refreshHardwareInfo() {
        runRefreshOp(
            "ref_hw", "硬件信息", required = setOf(521),
            optional = if (gaia.devMode()) setOf(630, 539, 533, 541) else emptySet()
        )
    }

    fun setNoise(mode: Int, level: Int) {
        val safeLevel = if (level == 1 || level == 4) level else 4
        val name = when {
            mode == 1 -> "关闭降噪"
            mode == 2 -> "通透"
            safeLevel == 1 -> "轻度降噪"
            else -> "均衡降噪"
        }
        val st = gaia.st
        if (!gaia.usable()) {
            showFeedback("未连接或链路无响应，切换降噪失败", toastToo = true)
            return
        }
        val isPending = opRegistry.contains("noise")
        val confirmedThisConn = st.ancConfirmedAt > 0L && st.ancConfirmedAt >= st.handshakeAt
        if (confirmedThisConn && st.noiseMode == mode && mode != 0 && !isPending) {
            showFeedback("已是「$name」（本轮已确认）", toastToo = true)
            return
        }
        if (confirmedThisConn && st.noiseMode == mode && st.ancLevel == safeLevel && !isPending) {
            showFeedback("已是「$name」（本轮已确认）", toastToo = true)
            return
        }
        val prevMode = st.noiseMode
        val prevLevel = st.ancLevel
        val prevConfirmedAt = st.ancConfirmedAt
        val op = beginOp(
            key = "noise",
            doingText = "正在切换降噪…",
            successText = "已切换到「$name」",
            ackCmd = 304,
            confirmCmds = intArrayOf(560),
            checker = {
                val cur = gaia.st
                cur.ancConfirmedAt > prevConfirmedAt &&
                    cur.noiseMode == mode &&
                    (mode != 0 || cur.ancLevel == safeLevel)
            },
            rollback = {
                gaia.restoreNoise(prevMode, prevLevel)
                if (gaia.usable()) gaia.sendForce(560)
            },
            ackFailureOnly = true
        ) ?: return

        val gen = gaia.gen()
        viewModelScope.launch {
            val res = gaia.sendAwaitWrite(304, mode, safeLevel, 0)
            if (res.isFailure) {
                failOp(op, "切换降噪失败：${res.exceptionOrNull()?.message ?: "发送未写出"}")
                return@launch
            }
            // 写出完成后再起算读回超时（条目 6）
            armOpTimeout(op)
            gaia.setOptimisticNoise(mode, safeLevel)
            delay(900L)
            if (gaia.gen() == gen && gaia.usable() && isOpActive(op)) {
                gaia.sendForce(560)
            }
        }
    }

    fun setFind(code: Int) {
        if (pendingDisconnectJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (!gaia.usable()) {
            clearFindState()
            showFeedback("未连接或链路无响应，查找操作失败", toastToo = true)
            return
        }
        if (code == 0 && opRegistry.contains("find")) {
            if (opRegistry.get("find")?.second?.findStop != null) return
            removePending("find")
        } else if (opRegistry.contains("find") ||
            (_uiState.value.findTarget == code && now - lastFindClickAt < 1200L)
        ) {
            showFeedback("查找操作进行中…", toastToo = false)
            return
        }
        lastFindClickAt = now
        val start = code == 2 || code == 4
        val stop = if (start) null else FindStopSequence()
        val name = when (code) {
            2 -> "左耳响铃"
            4 -> "右耳响铃"
            else -> "停止响铃"
        }
        val op = beginOp(
            key = "find",
            doingText = "正在$name…",
            successText = if (start) "${name}已开启（30秒自动停止）" else "已确认停止响铃",
            ackCmd = if (start) 288 else -1,
            confirmCmds = intArrayOf(544),
            checker = if (start) ({ gaia.st.findState == code }) else null,
            findStop = stop,
            rollback = {
                if (gaia.usable()) clearFindState()
                if (gaia.usable()) gaia.sendForce(544)
            },
            ackFailureOnly = true,
            onSuccess = {
                if (start) {
                    findDeadline = FindDeadline(gaia.st.deviceMac, code, SystemClock.elapsedRealtime() + 30_000L)
                    resumeFindTimer()
                } else {
                    clearFindState()
                }
            }
        ) ?: return

        if (stop != null) {
            findAutoStopJob?.cancel()
            _uiState.update { it.copy(findTarget = 0) }
        }
        viewModelScope.launch {
            val res = if (stop != null) writeFindStop(stop, op.gen, op)
            else gaia.sendAwaitWrite(27, 288, byteArrayOf(code.toByte()), expectedGen = op.gen)
            if (!isOpActive(op)) return@launch
            if (res.isFailure) {
                failOp(op, "${name}失败：${res.exceptionOrNull()?.message ?: "发送未写出"}")
                return@launch
            }
            armOpTimeout(op)
            // 288 应答会触发 544，此处仅在没有读回时补查一次。
            delay(if (start) 900L else 400L)
            if (gaia.gen() == op.gen && gaia.usable() && isOpActive(op)) {
                gaia.sendForce(544)
            }
        }
    }

    private suspend fun writeFindStop(stop: FindStopSequence, gen: Int, op: PendingOp? = null): Result<Unit> =
        withTimeoutOrNull(2_500L) {
            stop.write(canSend = { gaia.gen() == gen && gaia.usable() && (op == null || isOpActive(op)) }) { code, onFlushed ->
                gaia.sendAwaitWrite(27, 288, byteArrayOf(code.toByte()), expectedGen = gen, onFlushed = onFlushed)
            }
        } ?: Result.failure(IllegalStateException("停铃指令写出超时"))

    private fun resumeFindTimer() {
        val timer = findDeadline ?: return
        if (!gaia.usable() || opRegistry.contains("find")) return
        val remaining = timer.remaining(gaia.st.deviceMac, SystemClock.elapsedRealtime())
            ?: return clearFindState()
        _uiState.update { it.copy(findTarget = timer.target) }
        findAutoStopJob?.cancel()
        findAutoStopJob = viewModelScope.launch {
            delay(remaining)
            if (findDeadline === timer && gaia.usable() &&
                timer.remaining(gaia.st.deviceMac, SystemClock.elapsedRealtime()) == 0L) {
                lastFindClickAt = 0L
                setFind(0)
            }
        }
    }

    private fun clearFindState() {
        findAutoStopJob?.cancel()
        findAutoStopJob = null
        findDeadline = null
        _uiState.update { it.copy(findTarget = -1) }
    }

    fun switchOp(key: String, label: String, setCmd: Int, getCmd: Int, v: Int, cur: () -> Int) {
        val op = beginOp(
            key = key,
            doingText = "正在设置$label…",
            successText = "$label${if (v == 1) "已开启" else "已关闭"}",
            ackCmd = setCmd,
            confirmCmds = intArrayOf(getCmd),
            checker = { cur() == v },
            rollback = { if (gaia.usable()) gaia.sendForce(getCmd) },
            ackFailureOnly = true
        ) ?: return
        val gen = gaia.gen()
        viewModelScope.launch {
            val res = gaia.sendAwaitWrite(setCmd, v)
            if (res.isFailure) {
                failOp(op, "设置${label}失败：${res.exceptionOrNull()?.message ?: "发送未写出"}")
                return@launch
            }
            armOpTimeout(op)
            delay(400L)
            if (gaia.gen() == gen && gaia.usable() && isOpActive(op)) {
                gaia.sendForce(getCmd)
            }
        }
    }

    fun sendOp(
        key: String,
        label: String,
        successText: String,
        ackCmd: Int,
        confirmCmds: IntArray,
        checker: () -> Boolean,
        sendAction: suspend () -> Boolean,
        rollbackQuery: () -> Unit,
        readbackCmd: Int = -1
    ) {
        val op = beginOp(
            key = key,
            doingText = "正在设置$label…",
            successText = successText,
            ackCmd = ackCmd,
            confirmCmds = confirmCmds,
            checker = checker,
            rollback = rollbackQuery,
            ackFailureOnly = true
        ) ?: return
        val gen = gaia.gen()
        viewModelScope.launch {
            if (!sendAction()) {
                failOp(op, "设置${label}失败：未连接或发送未写出")
                return@launch
            }
            armOpTimeout(op)
            if (readbackCmd > 0) {
                delay(400L)
                if (gaia.gen() == gen && gaia.usable() && isOpActive(op)) {
                    gaia.sendForce(readbackCmd)
                }
            }
        }
    }

    fun setDoubleGesture(isLeft: Boolean, code: Int) {
        val st = gaia.st
        val label = if (isLeft) "左耳双击" else "右耳双击"
        sendOp(
            key = "double",
            label = label,
            successText = "${label}已设置",
            ackCmd = 258,
            confirmCmds = intArrayOf(514),
            checker = { if (isLeft) gaia.st.doubleL == code else gaia.st.doubleR == code },
            sendAction = {
                val ok = if (isLeft) {
                    if (st.doubleR < 0) false else gaia.sendAwaitWrite(258, code, st.doubleR).isSuccess
                } else {
                    if (st.doubleL < 0) false else gaia.sendAwaitWrite(258, st.doubleL, code).isSuccess
                }
                if (ok) {
                    viewModelScope.launch { delay(400L); if (gaia.usable()) gaia.sendForce(514) }
                }
                ok
            },
            rollbackQuery = { if (gaia.usable()) gaia.sendForce(514) }
        )
    }

    fun setLongOrTripleGesture(isLong: Boolean, isLeft: Boolean, code: Int) {
        val st = gaia.st
        val type = if (isLong) 5 else 6
        val key = if (isLong) "long" else "triple"
        val ackCmd = if (isLong) 3055 else 3056
        val label = (if (isLeft) "左耳" else "右耳") + (if (isLong) "长按" else "三击")
        sendOp(
            key = key,
            label = label,
            successText = "${label}已设置",
            ackCmd = ackCmd,
            confirmCmds = intArrayOf(561),
            checker = {
                if (isLong) {
                    if (isLeft) gaia.st.longL == code else gaia.st.longR == code
                } else {
                    if (isLeft) gaia.st.tripleL == code else gaia.st.tripleR == code
                }
            },
            sendAction = {
                val other = if (isLong) (if (isLeft) st.longR else st.longL)
                else (if (isLeft) st.tripleR else st.tripleL)
                val ok = if (other < 0) false else {
                    if (isLeft) gaia.sendAwaitWrite(305, type, code, other).isSuccess
                    else gaia.sendAwaitWrite(305, type, other, code).isSuccess
                }
                if (ok) {
                    viewModelScope.launch { delay(400L); if (gaia.usable()) gaia.sendForceAwaitWrite(561, type) }
                }
                ok
            },
            rollbackQuery = { if (gaia.usable()) viewModelScope.launch { gaia.sendForceAwaitWrite(561, type) } }
        )
    }

    fun setDualSwitch(v: Int) {
        if (opRegistry.contains("dualsw") || opRegistry.contains("dualdel")) {
            showFeedback("双连接操作进行中，等它完成再试", toastToo = true)
            return
        }
        val st = gaia.st
        if (st.localMac.isEmpty()) {
            showFeedback("还没读到本机地址，正在重新读取，请稍后再试", toastToo = true)
            gaia.sendForce(608)
            return
        }
        val op = beginOp(
            key = "dual",
            doingText = "正在设置双连接…",
            successText = "双连接${if (v == 1) "已开启" else "已关闭"}",
            ackCmd = 332,
            confirmCmds = intArrayOf(588),
            checker = { gaia.st.dualSwitch == v },
            rollback = { if (gaia.usable()) { gaia.sendForce(588); gaia.sendForce(585) } },
            timeoutMs = 4000L,
            ackFailureOnly = true
        ) ?: return
        val mac = GaiaClient.macBytes(st.localMac)
        if (mac == null) {
            failOp(op, "本机地址读错了，刷新双连后再试")
            return
        }
        val p = ByteArrayOutputStream().apply { write(mac); write(v) }.toByteArray()
        viewModelScope.launch {
            val res = gaia.sendAwaitWrite(27, 332, p)
            if (res.isFailure) {
                failOp(op, "双连接设置失败：${res.exceptionOrNull()?.message ?: "发送未写出"}")
                return@launch
            }
            armOpTimeout(op)
            delay(600L)
            if (gaia.usable() && isOpActive(op)) {
                gaia.sendForce(588)
                gaia.sendForce(585)
            }
        }
    }

    fun dualSwitchTo(target: DualDevice) {
        if (opRegistry.contains("dual") || opRegistry.contains("dualdel")) {
            showFeedback("双连接操作进行中，等它完成再试", toastToo = true)
            return
        }
        removePending("dualsw")
        if (target.state == 0) {
            showFeedback("这台设备现在没连着，正在尝试切换；不在附近的话会超时恢复原样", toastToo = false)
        }
        val op = beginOp(
            key = "dualsw",
            doingText = "正在切换双连接设备…",
            successText = "已切换到「${target.name}」",
            ackCmd = 330,
            confirmCmds = intArrayOf(587, 585),
            checker = { gaia.st.dualDevices.any { it.mac == target.mac && it.state == 2 } },
            rollback = { if (gaia.usable()) gaia.sendForce(585) },
            timeoutMs = 4000L,
            ackFailureOnly = true
        ) ?: return
        _uiState.update { it.copy(dualPendingMac = target.mac, dualPendingAction = "switch") }
        val p = ByteArrayOutputStream()
        for (dev in gaia.st.dualDevices) {
            p.write(dev.macBytes, 0, 6)
            p.write(if (dev.mac == target.mac) 2 else dev.state)
        }
        viewModelScope.launch {
            val res = gaia.sendAwaitWrite(27, 330, p.toByteArray())
            if (res.isFailure) {
                failOp(op, "切换双连接失败：${res.exceptionOrNull()?.message ?: "发送未写出"}")
                return@launch
            }
            armOpTimeout(op)
            delay(600L)
            if (gaia.usable() && isOpActive(op)) gaia.sendForce(585)
            delay(2100L)
            if (gaia.usable() && isOpActive(op)) gaia.sendForce(585)
        }
    }

    fun dualDisconnect(target: DualDevice) {
        if (opRegistry.contains("dual") || opRegistry.contains("dualdel")) {
            showFeedback("双连接操作进行中，等它完成再试", toastToo = true)
            return
        }
        removePending("dualsw")
        val op = beginOp(
            key = "dualsw",
            doingText = "正在断开双连接设备…",
            successText = "已断开「${target.name}」",
            ackCmd = 330,
            confirmCmds = intArrayOf(587, 585),
            checker = { gaia.st.dualDevices.any { it.mac == target.mac && it.state == 0 } },
            rollback = { if (gaia.usable()) gaia.sendForce(585) },
            timeoutMs = 4000L,
            ackFailureOnly = true
        ) ?: return
        _uiState.update { it.copy(dualPendingMac = target.mac, dualPendingAction = "disconnect") }
        val p = ByteArrayOutputStream()
        for (dev in gaia.st.dualDevices) {
            p.write(dev.macBytes, 0, 6)
            p.write(if (dev.mac == target.mac) 0 else dev.state)
        }
        viewModelScope.launch {
            val res = gaia.sendAwaitWrite(27, 330, p.toByteArray())
            if (res.isFailure) {
                failOp(op, "断开双连接失败：${res.exceptionOrNull()?.message ?: "发送未写出"}")
                return@launch
            }
            armOpTimeout(op)
            delay(600L)
            if (gaia.usable() && isOpActive(op)) gaia.sendForce(585)
            delay(2100L)
            if (gaia.usable() && isOpActive(op)) gaia.sendForce(585)
        }
    }

    fun deleteDualPairing(dev: DualDevice) {
        if (opRegistry.contains("dual") || opRegistry.contains("dualsw")) {
            showFeedback("双连接操作进行中，等它完成再试", toastToo = true)
            return
        }
        val st = gaia.st
        if (st.localMac.isEmpty()) {
            showFeedback("还没读到本机地址，正在重新读取，请稍后再试", toastToo = true)
            gaia.sendForce(608)
            return
        }
        val op = beginOp(
            key = "dualdel",
            doingText = "正在删除配对记录…",
            successText = "配对记录已删除",
            ackCmd = 333,
            confirmCmds = intArrayOf(585),
            checker = { gaia.st.dualDevices.none { it.mac == dev.mac } },
            rollback = { if (gaia.usable()) gaia.sendForce(585) },
            timeoutMs = 4000L,
            ackFailureOnly = true
        ) ?: return
        if (dev.macBytes.size != 6) {
            failOp(op, "这台设备的地址读错了，刷新双连后再试")
            return
        }
        val lm = GaiaClient.macBytes(st.localMac)
        if (lm == null) {
            failOp(op, "本机地址读错了，刷新双连后再试")
            return
        }
        val p = ByteArrayOutputStream().apply {
            write(dev.macBytes, 0, 6)
            write(lm, 0, 6)
        }.toByteArray()
        viewModelScope.launch {
            val res = gaia.sendAwaitWrite(27, 333, p)
            if (res.isFailure) {
                failOp(op, "删除配对记录失败：${res.exceptionOrNull()?.message ?: "发送未写出"}")
                return@launch
            }
            armOpTimeout(op)
            delay(600L)
            if (gaia.usable() && isOpActive(op)) gaia.sendForce(585)
            delay(2100L)
            if (gaia.usable() && isOpActive(op)) gaia.sendForce(585)
        }
    }

    fun refreshDual() {
        runRefreshOp("ref_dual", "双连接", required = setOf(608, 588, 585))
    }

    // ---- 设置项 ----
    fun setDevMode(enabled: Boolean) {
        gaia.setDevMode(enabled)
        TwsWidget.onCfgChanged(app)
        gaia.refreshBatPoll()
        _uiState.update { cur ->
            val nextTab = if (!enabled && cur.tab == 4) 3 else cur.tab
            cur.copy(
                devMode = enabled,
                devEntryRevealed = if (!enabled) false else cur.devEntryRevealed,
                tab = nextTab,
                logVersion = cur.logVersion + 1
            )
        }
        if (!enabled) devTapCount = 0
        if (enabled) showFeedback("开发者模式已开启", toastToo = true)
    }

    fun setLogEnabled(enabled: Boolean) {
        gaia.setLogEnabled(enabled)
        _uiState.update { it.copy(logEnabled = enabled) }
        showFeedback("记录日志${if (enabled) "已开启" else "已关闭"}", toastToo = true)
    }

    fun setDynamicColor(enabled: Boolean) {
        prefs.edit().putBoolean("dynamicColor", enabled).apply()
        _uiState.update { it.copy(dynamicColor = enabled) }
        showFeedback("莫奈取色${if (enabled) "已开启" else "已关闭"}", toastToo = true)
    }

    fun setThemeMode(mode: Int) {
        prefs.edit().putInt("themeMode", mode).apply()
        _uiState.update { it.copy(themeMode = mode) }
        val names = arrayOf("跟随系统", "浅色", "深色")
        showFeedback("主题：${names.getOrElse(mode) { "深色" }}", toastToo = true)
    }

    fun setAnimEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("anim", enabled).apply()
        _uiState.update { it.copy(animEnabled = enabled) }
        showFeedback("动画效果${if (enabled) "已开启" else "已关闭"}", toastToo = true)
    }

    fun setFramePolicy(policy: Int) {
        gaia.setFramePolicy(policy)
        _uiState.update { it.copy(framePolicy = policy) }
        showFeedback(
            if (policy == 0) "已切换到开源分层策略，重新连接生效" else "已切换到官方统一策略，重新连接生效",
            toastToo = true
        )
    }

    fun resetProtocolNegotiation() {
        gaia.resetProtocolNegotiation()
        showFeedback("已清除协议版本协商缓存，下次连接将重新探测 v4/v3", toastToo = true)
    }

    fun setFgService(enabled: Boolean) {
        gaia.setFgService(enabled)
        _uiState.update { it.copy(fgService = enabled) }
        if (enabled && (gaia.st.connected || gaia.st.connecting || gaia.st.reconnecting)) {
            gaia.clearFgFailed()
            fgsFailNotified = false
            if (!gaia.ensureForegroundService("用户开启保活")) {
                gaia.markFgFailed()
                // 启动失败回滚开关，不假装已开启保活
                gaia.setFgService(false)
                _uiState.update { it.copy(fgService = false) }
                showFeedback("保活服务没能启动，开关已恢复关闭（请检查电池优化或通知权限）", toastToo = true)
                return
            }
            lastFgsBucket = when {
                gaia.st.usable -> 2
                gaia.st.connecting -> 1
                gaia.st.reconnecting -> 3
                else -> 0
            }
        } else if (!enabled) {
            lastFgsBucket = 0
            gaia.stopForegroundService()
        }
        showFeedback("前台服务保连接${if (enabled) "已开启" else "已关闭"}", toastToo = true)
    }

    fun toggleRedactLog() = _uiState.update { it.copy(redactLog = !it.redactLog) }
    fun toggleSpamLog() = _uiState.update { it.copy(showSpamLog = !it.showSpamLog) }

    fun clearLogs() {
        gaia.clearLog()
        _uiState.update { it.copy(logVersion = it.logVersion + 1) }
    }

    fun bumpStats() = _uiState.update { it.copy(statsVersion = it.statsVersion + 1) }

    fun isSpamLog(line: String): Boolean =
        line.contains("cmd=548") || line.contains("548 JSON") || line.contains("(使用数据)")

    fun redactDisplayLine(line: String): String {
        if (!_uiState.value.redactLog) return line
        val st = gaia.st
        return PrivacyMask.redactLogText(
            raw = line,
            deviceName = st.deviceName,
            deviceMac = st.deviceMac,
            localMac = st.localMac,
            sn = st.sn,
            dualDevices = st.dualDevices,
            extraNames = gaia.knownSensitiveNames(),
            extraMacs = gaia.knownSensitiveMacs(),
            extraSns = gaia.knownSensitiveSns()
        )
    }

    fun exportLogText(): String {
        var t = gaia.logText()
        if (t.length > 200_000) t = t.substring(t.length - 200_000)
        if (!_uiState.value.redactLog) return t
        val st = gaia.st
        return PrivacyMask.redactLogText(
            raw = t,
            deviceName = st.deviceName,
            deviceMac = st.deviceMac,
            localMac = st.localMac,
            sn = st.sn,
            dualDevices = st.dualDevices,
            extraNames = gaia.knownSensitiveNames(),
            extraMacs = gaia.knownSensitiveMacs(),
            extraSns = gaia.knownSensitiveSns()
        )
    }

    // ---- 待确认操作管理（条目 6/7：严格 opId 身份校验 + 写出后再起算读回超时） ----
    private fun beginOp(
        key: String,
        doingText: String,
        successText: String,
        ackCmd: Int,
        confirmCmds: IntArray,
        checker: (() -> Boolean)?,
        rollback: (() -> Unit)?,
        timeoutMs: Long = 2500L,
        ackFailureOnly: Boolean = true,
        onSuccess: (() -> Unit)? = null,
        refreshTracker: RefreshTracker? = null,
        findStop: FindStopSequence? = null
    ): PendingOp? {
        if (opRegistry.contains(key)) {
            showFeedback("正在处理中…", toastToo = false)
            return null
        }
        if (!gaia.usable()) {
            showFeedback("未连接或链路无响应，操作失败", toastToo = true)
            return null
        }
        val op = PendingOp(
            key = key,
            label = doingText.replace("正在", "").replace("…", ""),
            successText = successText,
            ackCmd = ackCmd,
            confirmCmds = confirmCmds,
            checker = checker,
            rollback = rollback,
            gen = gaia.gen(),
            timeoutMs = timeoutMs,
            ackFailureOnly = ackFailureOnly,
            onSuccess = onSuccess,
            refreshTracker = refreshTracker,
            findStop = findStop
        )
        op.opId = opRegistry.register(key, op)
        // 写阶段安全兜底超时（正常情况下写出完成后 armOpTimeout 会改用精确的读回 timeoutMs）
        scheduleOpTimeout(op, timeoutMs + 4000L)
        syncPendingKeys()
        showFeedback(doingText, toastToo = false)
        return op
    }

    /** 写出 flush 完成后重新起算读回超时，杜绝队列拥堵抢占读回时间窗（条目 6）。 */
    private fun armOpTimeout(op: PendingOp) {
        if (!isOpActive(op)) return
        scheduleOpTimeout(op, op.timeoutMs)
    }

    private fun scheduleOpTimeout(op: PendingOp, waitMs: Long) {
        op.timeoutJob?.cancel()
        op.timeoutJob = viewModelScope.launch {
            delay(waitMs)
            if (!isOpActive(op)) return@launch
            val tracker = op.refreshTracker
            if (tracker != null) {
                if (!tracker.writesFinished) failOp(op, "${op.label}失败：查询写出超时")
                else finishRefresh(op, tracker)
                return@launch
            }
            if (op.readbackReceived && op.checker?.invoke() == true) {
                succeedOp(op)
                return@launch
            }
            val removed = opRegistry.removeIfMatches(op.key, op.opId) ?: return@launch
            removed.timeoutJob?.cancel()
            if (removed.key == "dualsw") {
                _uiState.update { it.copy(dualPendingMac = "", dualPendingAction = "") }
            }
            syncPendingKeys()
            removed.rollback?.invoke()
            showFeedback("${removed.label}没等到耳机读回确认，可能没生效，以当前显示为准", toastToo = true)
        }
    }

    private fun isOpActive(op: PendingOp): Boolean {
        val cur = opRegistry.get(op.key) ?: return false
        return cur.first == op.opId
    }

    private fun succeedOp(op: PendingOp, message: String = op.successText) {
        val removed = opRegistry.removeIfMatches(op.key, op.opId) ?: return
        removed.timeoutJob?.cancel()
        if (removed.key == "dualsw") {
            _uiState.update { it.copy(dualPendingMac = "", dualPendingAction = "") }
        }
        syncPendingKeys()
        removed.onSuccess?.invoke()
        showFeedback(message, toastToo = true)
    }

    /** 条目 7：严格按 opId 校验身份，旧 op 迟到的失败回调绝不会误杀同 key 的新重试。 */
    private fun failOp(op: PendingOp, msg: String) {
        val removed = opRegistry.removeIfMatches(op.key, op.opId) ?: return
        removed.timeoutJob?.cancel()
        if (removed.key == "dualsw") {
            _uiState.update { it.copy(dualPendingMac = "", dualPendingAction = "") }
        }
        syncPendingKeys()
        removed.rollback?.invoke()
        showFeedback(msg, toastToo = true)
    }

    private fun failAllPending() {
        val all = opRegistry.clearAll()
        if (all.isEmpty()) return
        _uiState.update { it.copy(dualPendingMac = "", dualPendingAction = "") }
        syncPendingKeys()
        for (op in all) {
            op.timeoutJob?.cancel()
            op.rollback?.invoke()
        }
        showFeedback("连接已断开，设置可能未生效", toastToo = true)
    }

    private fun removePending(key: String): PendingOp? {
        val op = opRegistry.removeAny(key)
        op?.timeoutJob?.cancel()
        if (key == "dualsw") {
            _uiState.update { it.copy(dualPendingMac = "", dualPendingAction = "") }
        }
        syncPendingKeys()
        return op
    }

    private fun syncPendingKeys() {
        _uiState.update { it.copy(pendingKeys = opRegistry.keys()) }
    }

    fun showFeedback(s: String, toastToo: Boolean) {
        val err = isErrorText(s)
        if (toastToo) {
            feedbackJob?.cancel()
            _uiState.update { it.copy(feedbackText = "") }
            _snackbar.tryEmit(SnackbarMessage(s, err))
            return
        }
        feedbackJob?.cancel()
        _uiState.update { it.copy(feedbackText = s, feedbackIsError = err) }
        if (s.isNotEmpty()) {
            feedbackJob = viewModelScope.launch {
                delay(if (err) 5000L else 3000L)
                _uiState.update { it.copy(feedbackText = "") }
            }
        }
    }

    fun humanStatus(raw: String?): String {
        if (raw.isNullOrEmpty()) return "未连接"
        if (raw.startsWith("连接失败")) {
            val m = raw.lowercase(Locale.US)
            val msg = when {
                m.contains("permission") || m.contains("security") ->
                    "连接失败：没有蓝牙权限，去设置里打开「附近设备」"
                m.contains("timeout") || m.contains("timed out") ->
                    "连接超时：耳机可能不在附近，或正连着别的设备"
                m.contains("refused") || m.contains("rejected") ->
                    "连接失败：耳机拒绝了连接，可能正连着别的设备，先断开那边再试"
                m.contains("busy") || m.contains("already") ->
                    "连接失败：蓝牙正忙，稍等几秒再试"
                else -> "连接失败：没连上耳机，确认耳机在附近、盒盖打开，再点连接"
            }
            return if (gaia.devMode()) "$msg（原始：$raw）" else msg
        }
        if (raw.startsWith("握手状态异常")) {
            return "已连接但耳机没正常回应，断开重连试试" + if (gaia.devMode()) "（原始：$raw）" else ""
        }
        if (raw == "配对已删除") return "配对已被删除，请在系统蓝牙里重新配对"
        return raw
    }

    private fun isErrorText(s: String): Boolean {
        val keys = arrayOf(
            "失败", "未响应", "未生效", "未发送", "无法", "拒绝",
            "异常", "没能", "没开", "没等到", "没连上", "打不开",
            "还没有", "还没读到", "连接已断开", "没有蓝牙权限", "没有上次",
            "没给", "读错"
        )
        return keys.any { s.contains(it) }
    }
}
