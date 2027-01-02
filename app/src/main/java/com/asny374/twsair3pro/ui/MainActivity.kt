package com.asny374.twsair3pro.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import com.asny374.twsair3pro.R
import com.asny374.twsair3pro.bluetooth.GaiaState
import com.asny374.twsair3pro.data.PrivacyMask
import com.asny374.twsair3pro.ui.screens.ControlScreen
import com.asny374.twsair3pro.ui.screens.HomeScreen
import com.asny374.twsair3pro.ui.screens.LogScreen
import com.asny374.twsair3pro.ui.screens.SettingsScreen
import com.asny374.twsair3pro.ui.screens.StatsScreen
import com.asny374.twsair3pro.ui.theme.TwsTheme

class MainActivity : ComponentActivity() {

    private val vm: MainViewModel by viewModels()
    private val permVersion = mutableIntStateOf(0)
    private val resumeTick = mutableIntStateOf(0)
    private val btEnabledState = mutableStateOf(false)
    private var pendingNotifGrantedAction: (() -> Unit)? = null

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (BluetoothAdapter.ACTION_STATE_CHANGED == intent.action) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                val enabled = state == BluetoothAdapter.STATE_ON
                btEnabledState.value = enabled
                if (enabled) {
                    resumeTick.intValue++
                    vm.autoConnectLast(hasBtPerm())
                }
            }
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        // 仅在用户实际完成系统授权弹窗交互后再标记 asked_，杜绝首次未弹窗就误判永久拒绝
        if (result.isNotEmpty()) {
            val ed = getSharedPreferences("tws", MODE_PRIVATE).edit()
            for (perm in result.keys) ed.putBoolean("asked_$perm", true)
            ed.apply()
        }
        permVersion.intValue++
        val btDenied = result[Manifest.permission.BLUETOOTH_CONNECT] == false
        val notifResult = if (Build.VERSION.SDK_INT >= 33) result[Manifest.permission.POST_NOTIFICATIONS] else null
        val notifDenied = notifResult == false
        val notifAction = pendingNotifGrantedAction
        pendingNotifGrantedAction = null
        if (notifResult == true) {
            notifAction?.invoke()
        }
        when {
            btDenied -> vm.showFeedback(
                if (permPermanentlyDenied(Manifest.permission.BLUETOOTH_CONNECT)) {
                    "蓝牙权限已被拒绝，去设置里打开「附近设备」才能连接耳机"
                } else {
                    "没给蓝牙权限，连不了耳机；点「申请权限」可再试"
                },
                toastToo = true
            )
            notifDenied -> vm.showFeedback(
                "通知权限没开，保活未启用；允许通知后可再开「前台服务保连接」",
                toastToo = true
            )
        }
        if (!btDenied && hasBtPerm()) {
            getSharedPreferences("tws", MODE_PRIVATE).edit().putBoolean("hadBtPerm", true).apply()
            vm.autoConnectLast(hasBtPerm = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        btEnabledState.value = vm.adapter()?.isEnabled == true
        try {
            val f = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(btStateReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(btStateReceiver, f)
            }
        } catch (_: Exception) {
        }

        // 冷启动仅申请核心蓝牙权限，不捆绑通知权限
        requestBtPermIfNeeded()
        vm.autoConnectLast(hasBtPerm())

        setContent {
            val ui by vm.uiState.collectAsState()
            val st by vm.gaiaState.collectAsState()
            val pv = permVersion.intValue
            val rTick = resumeTick.intValue
            val btEnabled = btEnabledState.value
            val btOk = remember(pv) { hasBtPerm() }
            val btPermDenied = remember(pv) { permPermanentlyDenied(Manifest.permission.BLUETOOTH_CONNECT) }
            val notifOk = remember(pv) { hasNotifPerm() }
            val notifPermDenied = remember(pv) {
                Build.VERSION.SDK_INT >= 33 && permPermanentlyDenied(Manifest.permission.POST_NOTIFICATIONS)
            }

            BackHandler(enabled = ui.tab != 0) {
                if (ui.tab == 4) vm.setTab(3) else vm.setTab(0)
            }

            TwsTheme(themeMode = ui.themeMode, dynamicColor = ui.dynamicColor) {
                TwsMainScaffold(
                    vm = vm,
                    ui = ui,
                    st = st,
                    hasBtPerm = btOk,
                    btEnabled = btEnabled,
                    resumeTick = rTick,
                    btPermanentlyDenied = btPermDenied,
                    hasNotifPerm = notifOk,
                    notifPermanentlyDenied = notifPermDenied,
                    onRequestBtPerm = { requestBtPermIfNeeded() },
                    onRequestNotifPerm = { onGranted -> requestNotifPermIfNeeded(onGranted) },
                    onOpenAppSettings = { openAppSettings() },
                    onEnableBluetooth = { promptEnableBluetooth() },
                    onOpenBtSettings = { openBluetoothSettings() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 权限已授予时清掉 asked_ 标记并记录 hadBtPerm，防止首次未答误报撤销或撤销后立刻误判永久拒绝（条目 12）
        val p = getSharedPreferences("tws", MODE_PRIVATE)
        val ed = p.edit()
        var dirty = false
        val btNow = hasBtPerm()
        if (btNow) {
            if (!p.getBoolean("hadBtPerm", false)) {
                ed.putBoolean("hadBtPerm", true)
                dirty = true
            }
            if (p.getBoolean("asked_${Manifest.permission.BLUETOOTH_CONNECT}", false)) {
                ed.remove("asked_${Manifest.permission.BLUETOOTH_CONNECT}")
                dirty = true
            }
        }
        if (Build.VERSION.SDK_INT >= 33 && hasNotifPerm() &&
            p.getBoolean("asked_${Manifest.permission.POST_NOTIFICATIONS}", false)
        ) {
            ed.remove("asked_${Manifest.permission.POST_NOTIFICATIONS}")
            dirty = true
        }
        if (dirty) ed.apply()

        permVersion.intValue++
        resumeTick.intValue++
        val enabledNow = vm.adapter()?.isEnabled == true
        btEnabledState.value = enabledNow
        vm.onForegroundChanged(true)
        if (!btNow) {
            val wasGranted = p.getBoolean("hadBtPerm", false)
            val st = vm.gaia.st
            // 仅当之前确实授予过或当前存在活跃连接/重连时才按“权限被撤销”收敛，避免首次授权未答误报
            if (wasGranted || st.connected || st.connecting || st.reconnecting) {
                p.edit().putBoolean("hadBtPerm", false).apply()
                vm.gaia.onPermissionRevoked()
            }
            return
        }
    }

    override fun onPause() {
        super.onPause()
        vm.onForegroundChanged(false)
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(btStateReceiver)
        } catch (_: Exception) {
        }
        if (isFinishing) {
            vm.onActivityFinishing()
        }
        super.onDestroy()
    }

    private fun hasBtPerm(): Boolean =
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun hasNotifPerm(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun permPermanentlyDenied(perm: String): Boolean =
        PrivacyMask.isPermanentlyDenied(
            granted = checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED,
            askedBefore = getSharedPreferences("tws", MODE_PRIVATE).getBoolean("asked_$perm", false),
            shouldShowRationale = shouldShowRequestPermissionRationale(perm)
        )

    private fun requestBtPermIfNeeded() {
        if (!hasBtPerm() && !permPermanentlyDenied(Manifest.permission.BLUETOOTH_CONNECT)) {
            permLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
        }
    }

    private fun requestNotifPermIfNeeded(onGranted: (() -> Unit)? = null) {
        if (hasNotifPerm()) {
            onGranted?.invoke()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            !permPermanentlyDenied(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            pendingNotifGrantedAction = onGranted
            permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
                vm.showFeedback("打不开系统设置，请手动到设置里给「TWS 轻控」开权限", toastToo = true)
            }
        }
    }

    private fun promptEnableBluetooth() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            openBluetoothSettings()
            return
        }
        try {
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: SecurityException) {
            openBluetoothSettings()
        } catch (_: Exception) {
            openBluetoothSettings()
        }
    }

    private fun openBluetoothSettings() {
        try {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        } catch (_: Exception) {
            vm.showFeedback("打不开蓝牙设置，请手动打开系统蓝牙", toastToo = true)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TwsMainScaffold(
    vm: MainViewModel,
    ui: MainUiState,
    st: GaiaState,
    hasBtPerm: Boolean,
    btEnabled: Boolean,
    resumeTick: Int,
    btPermanentlyDenied: Boolean,
    hasNotifPerm: Boolean,
    notifPermanentlyDenied: Boolean,
    onRequestBtPerm: () -> Unit,
    onRequestNotifPerm: ((() -> Unit)?) -> Unit,
    onOpenAppSettings: () -> Unit,
    onEnableBluetooth: () -> Unit,
    onOpenBtSettings: () -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }
    var snackbarIsError by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        vm.snackbar.collectLatest { msg ->
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarIsError = msg.isError
            snackbarHostState.showSnackbar(
                message = msg.text,
                duration = if (msg.isError) SnackbarDuration.Long else SnackbarDuration.Short
            )
        }
    }

    val title = st.deviceName.ifEmpty { "iQOO TWS Air3 Pro" }
    val statusDot = when {
        !btEnabled && vm.adapter() != null -> "蓝牙未开启"
        st.usable -> "● 已连接 · 蓝牙"
        st.connected && !st.linkAlive -> "● 链路无响应"
        st.reconnecting -> vm.humanStatus(st.statusText)
        st.connecting -> "连接中…"
        else -> vm.humanStatus(st.statusText)
    } + if (ui.devMode && st.handshakeOk) "  ·  GAIA v${st.gaiaVer}" else ""

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Image(
                                painter = painterResource(id = R.drawable.ic_launcher),
                                contentDescription = "TWS 轻控",
                                modifier = Modifier.size(36.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = statusDot,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when {
                                        st.connected && !st.linkAlive -> MaterialTheme.colorScheme.error
                                        st.usable -> MaterialTheme.colorScheme.primary
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    },
                    actions = {
                        if (ui.devMode) {
                            FilledTonalButton(
                                onClick = { vm.setTab(if (ui.tab == 4) 3 else 4) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier.padding(end = 8.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_nav_log),
                                    contentDescription = "日志",
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (ui.tab == 4) "设置" else "日志")
                            }
                        }
                    }
                )
                if (ui.feedbackText.isNotEmpty()) {
                    Text(
                        text = ui.feedbackText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (ui.feedbackIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 2.dp)
                    )
                }
            }
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = ui.tab == 0,
                    onClick = { vm.setTab(0) },
                    icon = { Icon(painterResource(R.drawable.ic_nav_home), contentDescription = "耳机") },
                    label = { Text("耳机") }
                )
                NavigationBarItem(
                    selected = ui.tab == 1,
                    onClick = { vm.setTab(1) },
                    icon = { Icon(painterResource(R.drawable.ic_nav_control), contentDescription = "控制") },
                    label = { Text("控制") }
                )
                NavigationBarItem(
                    selected = ui.tab == 2,
                    onClick = { vm.setTab(2) },
                    icon = { Icon(painterResource(R.drawable.ic_nav_stats), contentDescription = "统计") },
                    label = { Text("统计") }
                )
                NavigationBarItem(
                    selected = ui.tab == 3 || ui.tab == 4,
                    onClick = { vm.onSettingsNavTapped() },
                    icon = { Icon(painterResource(R.drawable.ic_nav_settings), contentDescription = "设置") },
                    label = { Text("设置") }
                )
            }
        },
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState) { data ->
                key(data) {
                    val dismissState = rememberSwipeToDismissBoxState(
                        confirmValueChange = { value ->
                            if (value != SwipeToDismissBoxValue.Settled) {
                                data.dismiss()
                                true
                            } else false
                        }
                    )
                    SwipeToDismissBox(
                        state = dismissState,
                        backgroundContent = {}
                    ) {
                        Snackbar(
                            snackbarData = data,
                            containerColor = if (snackbarIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.inverseSurface,
                            contentColor = if (snackbarIsError) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.inverseOnSurface
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Crossfade(
                targetState = ui.tab,
                animationSpec = tween(if (ui.animEnabled) 180 else 0),
                label = "tabCrossfade"
            ) { currentTab ->
                when (currentTab) {
                    0 -> HomeScreen(
                        vm = vm,
                        st = st,
                        ui = ui,
                        hasBtPerm = hasBtPerm,
                        btEnabled = btEnabled,
                        resumeTick = resumeTick,
                        btPermanentlyDenied = btPermanentlyDenied,
                        onRequestPerms = onRequestBtPerm,
                        onOpenAppSettings = onOpenAppSettings,
                        onEnableBluetooth = onEnableBluetooth,
                        onOpenBtSettings = onOpenBtSettings
                    )
                    1 -> ControlScreen(
                        vm = vm,
                        st = st,
                        ui = ui,
                        hasBtPerm = hasBtPerm,
                        btEnabled = btEnabled
                    )
                    2 -> StatsScreen(vm = vm, st = st, ui = ui)
                    3 -> SettingsScreen(
                        vm = vm,
                        ui = ui,
                        hasNotifPerm = hasNotifPerm,
                        notifPermanentlyDenied = notifPermanentlyDenied,
                        onRequestNotifPerm = onRequestNotifPerm,
                        onOpenAppSettings = onOpenAppSettings
                    )
                    else -> LogScreen(vm = vm, ui = ui)
                }
            }
        }
    }
}
