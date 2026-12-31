package io.github.gcbond.openhc

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.DisplayArea
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.platform.compat.DiagLog
import io.github.gcbond.openhc.platform.media.CallVolumeGate
import io.github.gcbond.openhc.platform.media.CallVolumeKeys
import io.github.gcbond.openhc.projection.ProjectionView
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.LogExport
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.PendingSetting
import io.github.gcbond.openhc.settings.ReconnectReminder
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.ui.HomeView
import io.github.gcbond.openhc.ui.SettingsView
import io.github.gcbond.openhc.usb.UsbBluetooth
import io.github.gcbond.openhc.ui.WirelessActions
import io.github.gcbond.openhc.wireless.PhoneLabel
import io.github.gcbond.openhc.wireless.WirelessController
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessStartFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 唯一的界面：首页、设置、全屏投屏页。连接本身在无线调度和前台服务里，界面关掉不影响。
 *
 * android4-support 分支：从 ComponentActivity + Compose 改成系统 [Activity] + 原生 View。
 * 状态仍由 StateFlow 推过来，这里订阅后在主线程重画当前页面。
 * 权限申请从 registerForActivityResult 改成 requestPermissions / startActivityForResult（兼容安卓 4.1）。
 *
 * 插线拉起、开机自动打开、开机静默连接的逻辑与原版一致，见各方法上的说明。
 */
class MainActivity : Activity() {

    private enum class Screen { HOME, SETTINGS, PROJECTION }

    private lateinit var settings: AppSettings

    /** 进设置页时「下次连接才生效」各项的值；回首页时对比，正在进行的连接用不上的改动弹框提醒。 */
    private var settingsOnEntry: Map<PendingSetting, String>? = null

    private val wireless: WirelessController get() = (application as OpenHcApp).wireless

    private lateinit var wirelessStart: WirelessStartFlow

    private lateinit var root: FrameLayout
    private var homeView: HomeView? = null
    private var settingsView: SettingsView? = null
    private var projectionView: ProjectionView? = null
    /** 投屏页外层容器与左上角提示文字：只建一次，状态变化时原地更新（不把 SurfaceView 摘下来重挂）。 */
    private var projectionFrame: FrameLayout? = null
    private var projectionOverlay: TextView? = null

    private var screen = Screen.HOME
    private var projectionWireless = false
    private var autoShownAttempt = 0
    private var autoShownWireless = 0

    // ---------- 中转 / 接收模式状态 ----------
    private var relayReceivers: List<io.github.gcbond.openhc.relay.RelayDiscovery.ReceiverInfo> = emptyList()
    private var relayScanning = false
    private var relaySelected: io.github.gcbond.openhc.relay.RelayDiscovery.ReceiverInfo? = null
    private var receiverDiscovery: io.github.gcbond.openhc.relay.RelayDiscoveryServer? = null
    private var relayControlServer: io.github.gcbond.openhc.relay.RelayControlServer? = null
    private var relayControlClient: io.github.gcbond.openhc.relay.RelayControlClient? = null
    @Volatile private var relayRemoteQr: String? = null
    @Volatile private var relayRemotePhase: Int = 0
    /** 上次记日志时的控制阶段：轮询加快后只在阶段变化时打日志，别每秒刷屏。 */
    private var relayLoggedPhase = -1
    /** 接收端已处理到的「回桌面」事件序号（-1 表示还没收到过第一份状态）。 */
    private var relaySeenHomeSeq = -1
    /** 与中转端控制长连接是否已建立。 */
    @Volatile private var relayControlConnected = false
    /** 中转端连接页当前显示的文字（镜像到接收端首页）。 */
    @Volatile private var relayMirrorTitle: String? = null
    @Volatile private var relayMirrorDetail: String? = null
    @Volatile private var relayMirrorNotice: String? = null
    /** 是否因为点了「车机」回到桌面、投屏被手机暂停（回前台时要重启一次恢复画面）。 */
    private var relayPaused = false
    private var relayViewing = false
    private var relayNoReceiverStopped = false

    /** 接收端投屏页点「车机」回了桌面：标记暂停，等回到前台再重启投屏，避免在桌面后台重启导致断开。 */
    private val relayPausedReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == io.github.gcbond.openhc.relay.RelayClientActivity.ACTION_RELAY_PAUSED) {
                relayPaused = true
                relayViewing = false
            }
        }
    }

    private lateinit var identity: IdentityLoader.Result
    private var scope: CoroutineScope? = null
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 接收模式：留在首页显示「等待中转勾选」的提示，并开发现服务；被勾选(收到「请连接」)后才进瘦客户端推画面。
        if (io.github.gcbond.openhc.settings.RelayPreferences(this).mode == io.github.gcbond.openhc.settings.RelayPreferences.MODE_RECEIVER) {
            startReceiverDiscovery()
        }
        settings = AppSettings(this)
        // 深浅色：设置里存着的那套（默认深色），页面重画时才读 Palette。
        io.github.gcbond.openhc.ui.Palette.dark = settings.darkTheme
        identity = IdentityLoader.load(this)
        wirelessStart = WirelessStartFlow(this) { wireless }

        root = FrameLayout(this).apply { setBackgroundColor(io.github.gcbond.openhc.ui.Palette.Background) }
        setContentView(root)
        // 窗口尺寸变化（分屏、调整分屏比例、横竖屏切换）后重新量窗口，下次连接按新尺寸声明。
        window.decorView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> recordWindowArea() }

        if (savedInstanceState == null) handleLaunch(intent)
        observe()
        ContextCompat.registerReceiver(
            this,
            relayPausedReceiver,
            android.content.IntentFilter(io.github.gcbond.openhc.relay.RelayClientActivity.ACTION_RELAY_PAUSED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /**
     * 订阅三份状态（有线、无线、各自的解码器与触摸重置计数）。
     * 每次变化都重画当前页面：页面结构简单，整体重建比做增量更新可靠，也不会有漏更新。
     */
    private fun observe() {
        val j = Job()
        job = j
        val s = CoroutineScope(Dispatchers.Main + j)
        scope = s
        s.launch { wireless.state.collect { renderCurrent() } }
        // 解码器、触摸重置只有投屏页用得到：不在投屏页时不必因此把首页/设置页整页重画一遍。
        s.launch { wireless.decoder.collect { if (screen == Screen.PROJECTION) showProjection() } }
        s.launch { wireless.touchResets.collect { if (screen == Screen.PROJECTION) showProjection() } }
        renderCurrent()
    }

    override fun onDestroy() {
        job?.cancel()
        try { unregisterReceiver(relayPausedReceiver) } catch (_: IllegalArgumentException) {}
        relayControlServer?.stop()
        relayControlClient?.close()
        receiverDiscovery?.stop()
        projectionView?.attachDecoder(null)
        // 圆点显隐由常驻 WirelessService 托管，这里不再移除；避免 Activity 重建时圆点被撤。
        super.onDestroy()
    }

    /**
     * 决定现在显示哪一页。
     *
     * 自动切投屏：任何一边进入投屏就切到投屏页；用户按返回回首页后，同一次连接不再强拉回去（用 attempt 记）。
     * 投屏结束回首页；要输连接码时也从设置页回首页。
     */
    private fun renderCurrent() {
        val w = wireless.state.value
        // 中转模式本机不出画面（画面经 relay 交给接收端）：不自动切投屏页，也不停留在投屏页。
        val relayMode = io.github.gcbond.openhc.settings.RelayPreferences(this).isRelay

        if (!relayMode && w.phase == WirelessPhase.PROJECTING && autoShownWireless != w.attempt) {
            autoShownWireless = w.attempt
            projectionWireless = true
            screen = Screen.PROJECTION
        }
        if (screen == Screen.PROJECTION) {
            val still = !relayMode && w.phase == WirelessPhase.PROJECTING
            if (!still) screen = Screen.HOME
        }

        when (screen) {
            Screen.HOME -> showHome(w)
            Screen.SETTINGS -> showSettings()
            Screen.PROJECTION -> showProjection()
        }
    }

    private fun showHome(
        w: io.github.gcbond.openhc.wireless.WirelessUiState,
    ) {
        detachProjection()
        val view = homeView ?: HomeView(this).also { homeView = it }
        val relay = io.github.gcbond.openhc.settings.RelayPreferences(this)

        val wirelessActions = WirelessActions(
            onStart = { wirelessStart.start() },
            onStop = { wireless.stop() },
            onShowProjection = {
                if (w.phase == WirelessPhase.PROJECTING) {
                    projectionWireless = true
                    screen = Screen.PROJECTION
                    renderCurrent()
                }
            },
            onOpenSettings = ::openSettings,
            onOpenAppSettings = { wirelessStart.openAppSettings() },
            onOpenWriteSettings = { wirelessStart.openWriteSettings() },
            onEnableBluetooth = { wirelessStart.requestEnableBluetooth() },
            onResetTrustStore = { wireless.resetTrustStoreAndStart() },
            // 首页扫码卡片右上角的快捷切换：改设置（车机自带热点是车主配的，切过去就当没选它）再重画。
            onSwitchWirelessMode = { direct ->
                val prefs = io.github.gcbond.openhc.settings.WirelessPreferences(this)
                prefs.wifiDirect = direct
                prefs.carHotspot = false
                renderCurrent()
            },
            // 首页「快速回连」：和设置页「让车机连这台手机」同一个动作，只是不用手选——直接拨上次连成功的那台。
            onQuickConnect = { quickConnect() },
            // 首页设备列表：车主选了哪台已配对手机，就让车机主动回连哪台，不用重新扫码。
            onConnectDevice = { address ->
                val label = io.github.gcbond.openhc.wireless.PhoneLabel.of(this, address)
                Toast.makeText(this, getString(R.string.home_quick_connect_toast, label), Toast.LENGTH_SHORT).show()
                wirelessStart.reconnect(address, "首页设备列表选择")
            },
        )

        if (relay.mode == io.github.gcbond.openhc.settings.RelayPreferences.MODE_RECEIVER) {
            startReceiverDiscovery()
            ensureRelayControlClient()
            view.renderReceiver(
                wireless = w,
                qr = relayRemoteQr,
                phaseOrdinal = relayRemotePhase,
                relayConnected = relayControlConnected,
                mirrorTitle = relayMirrorTitle,
                mirrorDetail = relayMirrorDetail,
                mirrorNotice = relayMirrorNotice,
                canControl = true,
                onWireless = { relayControlClient?.sendCommand(io.github.gcbond.openhc.relay.RelayControlConst.CMD_START) },
                onQuick = { relayControlClient?.sendCommand(io.github.gcbond.openhc.relay.RelayControlConst.CMD_QUICK) },
                onStop = { relayControlClient?.sendCommand(io.github.gcbond.openhc.relay.RelayProtocol.CTRL_STOP) },
                onOpenSettings = ::openSettings,
                onToggleTheme = ::applyTheme,
            )
            setContent(view)
            return
        }

        if (relay.mode == io.github.gcbond.openhc.settings.RelayPreferences.MODE_RELAY) {
            ensureRelayControlServer()
            // 中转模式下若触发了回连/连接，但没有勾选可用接收端，就停止连接并提示。
            val sel = relay.selectedIp
            val phase = wireless.state.value.phase
            if (sel.isNotEmpty()) {
                relayNoReceiverStopped = false
            } else if (phase != WirelessPhase.IDLE && phase != WirelessPhase.STOPPING && !relayNoReceiverStopped) {
                relayNoReceiverStopped = true
                wireless.stop()
                Toast.makeText(this, "没有可用的接收端，已停止连接", Toast.LENGTH_LONG).show()
            }
            view.renderRelay(
                wireless = w,
                identity = identity,
                wirelessActions = wirelessActions,
                onShowProjection = {
                    if (w.phase == WirelessPhase.PROJECTING) {
                        projectionWireless = true
                        screen = Screen.PROJECTION
                        renderCurrent()
                    }
                },
                onOpenSettings = ::openSettings,
                onToggleTheme = ::applyTheme,
                receivers = relayReceivers,
                devices = io.github.gcbond.openhc.connection.ConnectDeviceList.load(this),
                scanning = relayScanning,
                selectedIp = relaySelected?.ip,
                onScan = { startRelayScan() },
                onSelect = { info ->
                    relaySelected = info
                    val rp = io.github.gcbond.openhc.settings.RelayPreferences(this)
                    rp.selectedIp = info.ip
                    rp.recvWidth = info.width
                    rp.recvHeight = info.height
                    rp.recvFps = info.fps
                    rp.recvClarity = info.clarity
                    rp.recvDpi = info.dpi
                    rp.recvDensity = info.density.toFloat()
                    renderCurrent()
                },
            )
            setContent(view)
            return
        }

        view.render(
            wireless = w,
            identity = identity,
            wirelessActions = wirelessActions,
            onShowProjection = {
                if (w.phase == WirelessPhase.PROJECTING) {
                    projectionWireless = true
                    screen = Screen.PROJECTION
                    renderCurrent()
                }
            },
            onOpenSettings = ::openSettings,
            onToggleTheme = ::applyTheme,
        )
        setContent(view)
    }

    /** 顶上太阳 / 月亮切换：设置里记下来，重画当前页（配色是 `get()` 属性，重画时才读）。 */
    private fun applyTheme(dark: Boolean) {
        settings.darkTheme = dark
        renderCurrent()
    }

    /** 中转模式：开控制服务（39102），接收端首页连它来镜像无线入口/二维码、远程开始停止。 */
    private fun ensureRelayControlServer() {
        if (relayControlServer != null) return
        relayControlServer = io.github.gcbond.openhc.relay.RelayControlServer(
            onCommand = { cmd ->
                when (cmd) {
                    io.github.gcbond.openhc.relay.RelayControlConst.CMD_START -> runOnUiThread { wirelessStart.start() }
                    io.github.gcbond.openhc.relay.RelayControlConst.CMD_QUICK -> runOnUiThread { quickConnect() }
                    io.github.gcbond.openhc.relay.RelayControlConst.CMD_RESTART -> runOnUiThread {
                        wireless.stop()
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (WirelessPreferences(this).lastPhone != null) {
                                quickConnect()
                            } else {
                                wirelessStart.start()
                            }
                        }, 200)
                    }
                    io.github.gcbond.openhc.relay.RelayProtocol.CTRL_STOP -> runOnUiThread { wireless.stop() }
                }
                val ws = wireless.state.value
                io.github.gcbond.openhc.relay.ControlState(
                    ws.phase.ordinal,
                    ws.qrCode?.takeIf { ws.phase == WirelessPhase.WAITING_FOR_SCAN },
                    io.github.gcbond.openhc.relay.RelayHomeSignal.current(),
                    io.github.gcbond.openhc.ui.wirelessPhaseTitle(this, ws),
                    io.github.gcbond.openhc.ui.wirelessHint(this, ws),
                    ws.notice?.let { io.github.gcbond.openhc.ui.wirelessNoticeText(this, it) },
                )
            },
            log = { android.util.Log.i("OpenHC-Relay", it) },
        ).also { it.start() }
    }

    /** 接收模式：连中转控制服务，拿中转端的二维码/状态来镜像显示。 */
    private fun ensureRelayControlClient() {
        if (relayControlClient != null) return
        val ip = io.github.gcbond.openhc.settings.RelayPreferences(this).serverIp.ifEmpty { "192.168.43.1" }
        relayControlClient = io.github.gcbond.openhc.relay.RelayControlClient(
            ip,
            onState = { phase, qr, homeSeq, title, detail, notice ->
                if (phase != relayLoggedPhase) {
                    relayLoggedPhase = phase
                    android.util.Log.i("OpenHC-Relay", "控制状态 phase=$phase qrLen=${qr?.length ?: 0} homeSeq=$homeSeq")
                }
                runOnUiThread {
                    // 点了「车机」图标：中转端把序号 +1，接收端轮询到变化就让投屏页回设备桌面。
                    if (relaySeenHomeSeq < 0) {
                        relaySeenHomeSeq = homeSeq
                    } else if (homeSeq > relaySeenHomeSeq) {
                        relaySeenHomeSeq = homeSeq
                        sendBroadcast(
                            android.content.Intent(io.github.gcbond.openhc.relay.RelayClientActivity.ACTION_RELAY_HOME)
                                .setPackage(packageName),
                        )
                    }
                    // 中转端连接页的标题/说明/错误原样镜像过来。
                    val mirrorChanged = title != relayMirrorTitle || detail != relayMirrorDetail || notice != relayMirrorNotice
                    relayMirrorTitle = title
                    relayMirrorDetail = detail
                    relayMirrorNotice = notice
                    if (phase != relayRemotePhase || qr != relayRemoteQr || mirrorChanged) {
                        relayRemotePhase = phase
                        relayRemoteQr = qr
                        renderCurrent()
                    }
                    // 中转端已进入投屏：接收端自动进瘦客户端连 relay(39100) 收流显示。
                    if (phase == WirelessPhase.PROJECTING.ordinal && !relayViewing && !relayPaused) {
                        relayViewing = true
                        val i = android.content.Intent(this, io.github.gcbond.openhc.relay.RelayClientActivity::class.java)
                        i.putExtra("relay_ip", ip)
                        startActivity(i)
                    } else if (phase == WirelessPhase.IDLE.ordinal) {
                        relayPaused = false
                        // 中转端停止/断开：让接收端投屏页立刻退出，别停在最后一帧（STOP 帧可能因连接关闭丢失，这里兜底）。
                        if (relayViewing) {
                            relayViewing = false
                            sendBroadcast(
                                android.content.Intent(io.github.gcbond.openhc.relay.RelayClientActivity.ACTION_RELAY_STOPPED)
                                    .setPackage(packageName),
                            )
                        }
                    }
                }
            },
            onConnected = { ok ->
                runOnUiThread {
                    if (ok != relayControlConnected) {
                        relayControlConnected = ok
                        renderCurrent()
                    }
                }
            },
            log = { android.util.Log.i("OpenHC-Relay", it) },
        ).also { it.start() }
    }

    /** 接收模式：开发现服务等待中转扫描/勾选；收到「请连接」后就进瘦客户端并连中转。 */
    private fun startReceiverDiscovery() {
        if (receiverDiscovery != null) return
        receiverDiscovery = io.github.gcbond.openhc.relay.RelayDiscoveryServer(
            infoProvider = {
                val clarity = ClarityPreferences(this).clarity.ordinal
                val videoPrefs = io.github.gcbond.openhc.settings.VideoPreferences(this)
                try {
                    val screen = io.github.gcbond.openhc.connection.DisplayArea.screenFor(this, settings.fullScreen)
                    val d = io.github.gcbond.openhc.connection.DisplayPlan.resolve(
                        screen, io.github.gcbond.openhc.connection.ResolutionChoice.Auto,
                        settings.fps, settings.uiScalePercent, settings.resolutionPercent,
                        softwareDecode = videoPrefs.softwareDecode,
                        decoderMaxFps = io.github.gcbond.openhc.connection.DisplayPlan.decoderMaxFps(screen, videoPrefs.softwareDecode),
                    )
                    io.github.gcbond.openhc.relay.RelayDiscovery.ReceiverInfo(
                        "", android.os.Build.MODEL ?: "接收端", d.width, d.height, d.fps, clarity, d.dpi, d.density,
                    )
                } catch (_: Exception) {
                    val dm = resources.displayMetrics
                    io.github.gcbond.openhc.relay.RelayDiscovery.ReceiverInfo(
                        "", android.os.Build.MODEL ?: "接收端", dm.widthPixels, dm.heightPixels, 60, clarity,
                    )
                }
            },
            onConnect = { relayIp ->
                // 记下中转端在本网段的 IP：投屏页用它连 relay（有线/多网卡场景尤其关键）。
                io.github.gcbond.openhc.settings.RelayPreferences(this).serverIp = relayIp
                android.util.Log.i("OpenHC-Relay", "中转端已就绪，等其开始推流后再自动进入投屏：$relayIp")
            },
            log = { android.util.Log.i("OpenHC-Relay", it) },
        ).also { it.start() }
    }

    /** 扫描同网段开了「接收模式」的设备（后台线程扫，完成后重画首页）。 */
    private fun startRelayScan() {
        if (relayScanning) return
        relayScanning = true
        renderCurrent()
        // 上次选中的接收端优先单播探测：命中就立刻返回，不用每次全量扫 254 个 IP。
        val preferred = io.github.gcbond.openhc.settings.RelayPreferences(this).selectedIp
        Thread({
            val list = try { io.github.gcbond.openhc.relay.RelayDiscovery.scan(preferredIp = preferred) } catch (_: Exception) { emptyList() }
            runOnUiThread { relayReceivers = list; relayScanning = false; renderCurrent() }
        }, "RelayScan").start()
    }

    /**
     * 首页「快速回连」：和设置页「让车机连这台手机」走同一套（[WirelessStartFlow.reconnect]），
     * 区别只是不用车主手选——直接拨上次连成功的那台手机。
     *
     * 还没连成功过任何手机时不拨：先提示用「开始连接」扫码连一次，之后这个按钮就有目标了。
     */
    private fun quickConnect() {
        val last = WirelessPreferences(this).lastPhone
        if (last == null) {
            // 还没连成功过任何手机：没有可拨的目标，退回扫码（连上一次之后这个按钮就有目标了）。
            wirelessStart.start()
            return
        }
        Toast.makeText(this, getString(R.string.home_quick_connect_toast, PhoneLabel.of(this, last)), Toast.LENGTH_LONG).show()
        // 走「车机主动回连」这条：车机去拨手机的蓝牙控制通道，手机不会把它当成「附近的发现」，
        // 屏幕上也就不用弹确认卡片 —— 这是 hicar-android-demo 已验证过的免确认回连路径。
        // 以前这里是「出二维码 + 顺手拨一下」，手机那边一律走发现流程，每次都得手动点「连接」。
        wirelessStart.reconnect(last, "首页快速回连")
    }

    /** 打开设置页：先记下「下次连接才生效」各项此刻的值，回来时对比。 */    private fun openSettings() {
        settingsOnEntry = pendingSettingsSnapshot()
        screen = Screen.SETTINGS
        renderCurrent()
    }

    /**
     * 从设置页回首页：有连接正用着旧设置（已经连上，或者已经开始、还在等手机）时，把改了、但要重新连接才生效的项列出来
     * 提醒一下；没在连接时下一次连接自然按新设置，不提醒。
     */
    private fun closeSettings() {
        val before = settingsOnEntry
        settingsOnEntry = null
        wireless.onSettingsClosed()
        screen = Screen.HOME
        renderCurrent()
        if (before == null) return
        val app = application as OpenHcApp
        val w = app.wireless.state.value
        val changed = ReconnectReminder.changed(
            before,
            pendingSettingsSnapshot(),
            wiredActive = false,
            wirelessActive = ReconnectReminder.wirelessUsesOldSettings(w.phase),
        )
        if (changed.isNotEmpty()) showReconnectReminder(changed, w.phase == WirelessPhase.PROJECTING)
    }

    /** 「下次连接才生效」各项的当前值。键和设置页上显示的名字对得上。 */
    private fun pendingSettingsSnapshot(): Map<PendingSetting, String> {
        val audio = AudioPreferences(this)
        val wirelessPrefs = WirelessPreferences(this)
        return PendingSetting.values().associateWith { key ->
            when (key) {
                PendingSetting.FPS -> settings.fps.toString()
                PendingSetting.UI_SCALE -> settings.uiScalePercent.toString()
                PendingSetting.RESOLUTION -> settings.resolutionPercent.toString()
                PendingSetting.CLARITY -> ClarityPreferences(this).clarity.name
                PendingSetting.FULL_SCREEN -> settings.fullScreen.toString()
                PendingSetting.MEDIA_KEYS -> MediaKeyPreferences(this).enabled.toString()
                PendingSetting.BLUETOOTH_ADDRESS -> settings.manualBluetoothAddress.orEmpty()
                PendingSetting.AUDIO_ENABLED -> audio.enabled.toString()
                PendingSetting.AUDIO_DELAY -> audio.delayMillis.toString()
                PendingSetting.NAVIGATION_STREAM -> audio.navigationStream.toString()
                PendingSetting.MEDIA_STREAM -> audio.mediaStream.toString()
                PendingSetting.CALL_STREAM -> audio.callStream.toString()
                PendingSetting.CALL_QUIETER -> audio.callQuieterDb.toString()
                PendingSetting.NAVIGATION_GAIN -> audio.navigationGainDb.toString()
                PendingSetting.WIRELESS_MODE -> wirelessPrefs.carHotspot.toString()
                PendingSetting.CAR_HOTSPOT_NAME -> wirelessPrefs.carHotspotName
                PendingSetting.CAR_HOTSPOT_PASSWORD -> wirelessPrefs.carHotspotPassword
                PendingSetting.CAR_HOTSPOT_BAND -> wirelessPrefs.carHotspotFiveGhz.toString()
            }
        }
    }

    /** 设置页上这一项的名字。 */
    private fun PendingSetting.label(): Int = when (this) {
        PendingSetting.FPS -> R.string.settings_fps
        PendingSetting.UI_SCALE -> R.string.settings_ui_scale
        PendingSetting.RESOLUTION -> R.string.settings_resolution
        PendingSetting.CLARITY -> R.string.settings_clarity
        PendingSetting.FULL_SCREEN -> R.string.settings_full_screen
        PendingSetting.MEDIA_KEYS -> R.string.settings_media_keys
        PendingSetting.BLUETOOTH_ADDRESS -> R.string.settings_bt
        PendingSetting.AUDIO_ENABLED -> R.string.settings_audio_enabled
        PendingSetting.AUDIO_DELAY -> R.string.settings_audio_delay
        PendingSetting.NAVIGATION_STREAM -> R.string.settings_audio_navigation_stream
        PendingSetting.MEDIA_STREAM -> R.string.settings_audio_media_stream
        PendingSetting.CALL_STREAM -> R.string.settings_audio_call_stream
        PendingSetting.CALL_QUIETER -> R.string.settings_audio_call_quieter
        PendingSetting.NAVIGATION_GAIN -> R.string.settings_audio_navigation_gain
        // android4 分支没有 main 的三种无线方式，只有「车机自带热点」一个开关，名字用它的。
        PendingSetting.WIRELESS_MODE -> R.string.settings_car_hotspot
        PendingSetting.CAR_HOTSPOT_NAME -> R.string.settings_car_hotspot_name
        PendingSetting.CAR_HOTSPOT_PASSWORD -> R.string.settings_car_hotspot_password
        PendingSetting.CAR_HOTSPOT_BAND -> R.string.settings_car_hotspot_5g
    }

    /** 列出改了、但要重新连接才生效的项。 */
    private fun showReconnectReminder(changed: List<PendingSetting>, projecting: Boolean) {
        val names = changed.joinToString("\n") { "· " + getString(it.label()) }
        val message = getString(R.string.settings_reconnect_reminder_message, names) +
            if (projecting) "\n\n" + getString(R.string.settings_reconnect_reminder_projection) else ""
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.settings_reconnect_reminder_title)
            .setMessage(message)
            .setPositiveButton(R.string.settings_reconnect_reminder_ok, null)
            .show()
    }

    private fun showSettings() {
        detachProjection()
        val view = settingsView ?: SettingsView(this).also { settingsView = it }
        view.render(
            settings = settings,
            // 开了外置蓝牙并跑起来时，设置页显示的「车机蓝牙地址」就是 dongle 的。
            systemBluetoothAddress = UsbBluetooth.addressInUse(this) ?: DeviceInfo.systemBluetoothAddress(this),
            // 「自动读取」按钮：用户手动触发，把所有来源的候选值都列出来让车主挑。
            onReadCandidates = { DeviceInfo.bluetoothAddressCandidates(this) },
            // 设置页「让车机连这台手机」：先回首页（连接码、进度都在首页显示），再让车机主动拨这台手机。
            onReconnectPhone = { address ->
                screen = Screen.HOME
                renderCurrent()
                wirelessStart.reconnect(address)
            },
            onBack = {
                wireless.onSettingsClosed()
                screen = Screen.HOME
                renderCurrent()
            },
            onToggleTheme = ::applyTheme,
        )
        setContent(view)
    }

    private fun showProjection() {
        val decoder = wireless.decoder.value
        val state = wireless.state.value.projection
        val resets = wireless.touchResets.value

        val view = projectionView ?: ProjectionView(this).also { projectionView = it }
        view.fullScreen = io.github.gcbond.openhc.connection.DisplayArea.activeFullScreen
        view.immersive = true
        view.setVideoSize(state.videoWidth, state.videoHeight)
        view.onInput = { input: HiSightInput ->
            wireless.sendInput(input)
        }
        view.attachDecoder(decoder)
        // touchResets 变了就重置一次触摸状态（发送端报告触摸对不上时）。
        if (view.tag != resets) {
            view.tag = resets
            view.resetTouches()
        }

        // 外层容器和提示文字只建一次：状态变化时原地更新文字，别把 SurfaceView 摘下来重挂（会闪黑、短暂停帧）。
        val frame = projectionFrame ?: FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }.also { f ->
            f.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val overlay = TextView(this).apply {
                setTextColor(android.graphics.Color.WHITE)
                textSize = 15f
                setBackgroundColor(0xAA000000.toInt())
                setPadding(dp(8), dp(6), dp(8), dp(6))
                visibility = View.GONE
            }
            f.addView(
                overlay,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(12)
                    topMargin = dp(12)
                },
            )
            projectionFrame = f
            projectionOverlay = overlay
        }

        val message = when {
            !state.firstFrame -> getString(R.string.projection_waiting_frame)
            state.decoderProblem != null -> getString(R.string.projection_decoder_problem, state.decoderProblem)
            else -> ""
        }
        projectionOverlay?.let { overlay ->
            if (message.isEmpty()) {
                overlay.visibility = View.GONE
            } else {
                overlay.text = message
                overlay.visibility = View.VISIBLE
            }
        }
        setContent(frame)
    }

    /** 换页时把投屏视图从窗口上摘下来（Surface 还给解码器前要先断开）。 */
    private fun detachProjection() {
        projectionView?.let { view ->
            projectionFrame?.let { frame ->
                if (frame.parent != null) (frame.parent as ViewGroup).removeView(frame)
            }
            view.attachDecoder(null)
        }
        // 投屏页摘掉后投屏视图不再是窗口全部内容，下一帧按首页内容区重新量一次窗口（分屏比例可能在投屏期间变过）。
        root.post { recordWindowArea() }
    }

    /**
     * 记下 Activity 窗口的实际像素（连接前就能拿到，用来按可用窗口声明画布）：
     * - 安卓 11 起直接用 currentWindowMetrics，分屏时就是本应用那一块窗口；
     * - 更老的系统由「decor 内容区 + 系统栏」反推；投屏页显示时 decor 只占投屏视图，不量。
     * 整屏或窗口尺寸变化时 [decorView] 的布局监听会再调一次。
     */
    private fun recordWindowArea() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && DisplayArea.projectionVisible) return
        val width: Int
        val height: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            width = bounds.width()
            height = bounds.height()
        } else {
            val decor = window.decorView
            if (decor.width <= 0 || decor.height <= 0) return
            val insets = ViewCompat.getRootWindowInsets(decor)
            if (insets != null) {
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                width = decor.width + bars.left + bars.right
                height = decor.height + bars.top + bars.bottom
            } else {
                val point = android.graphics.Point()
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.getSize(point)
                width = point.x
                height = point.y
            }
        }
        if (width > 0 && height > 0) DisplayArea.onWindowArea(this, width, height)
    }

    private fun setContent(view: android.view.View) {
        if (root.childCount == 1 && root.getChildAt(0) === view) return
        root.removeAllViews()
        root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        // 手机点「车机」图标暂停投屏时要回车机桌面，只在界面在前台时处理（见 CarHome）。
        io.github.gcbond.openhc.connection.CarHome.attach(this)
        // 记下底部导航栏的实际高度（不管此刻显不显示），「全屏显示」关时按它让出画面、算声明尺寸。
        root.post {
            val bar = navigationBarHeight()
            if (bar > 0) io.github.gcbond.openhc.connection.DisplayArea.measuredNavigationBarHeight = bar
            recordWindowArea()
        }
        wireless.onAppForeground()
    }

    override fun onPause() {
        io.github.gcbond.openhc.connection.CarHome.detach(this)
        super.onPause()
    }

    private fun navigationBarHeight(): Int {
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    /**
     * 界面没处理的方向盘、媒体键交给 [io.github.gcbond.openhc.input.MediaKeys]：有能发键的连接时转给手机并吃掉，
     * 系统就不再把它派给别的媒体应用；没有连接时照常交给系统。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleVolumeKey(event)) return true
        return io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        // 音量键按下时已经调过（见 handleVolumeKey），抬起也吃掉，免得系统再调一次。
        if (CallVolumeKeys.isVolumeKey(keyCode) && CallVolumeGate.active()) return true
        return io.github.gcbond.openhc.input.MediaKeys.onWindowKey(event) || super.onKeyUp(keyCode, event)
    }

    /**
     * 通话声音在响时，车机音量键改成调通话音量。
     *
     * 为什么要在界面里接住：通话那一路的音轨在 `STREAM_VOICE_CALL` 上，而我们没走通话模式，车机的音量键
     * 只调 `STREAM_MUSIC`，通话中按音量键完全没反应（rk3399 实测）。车机音量键是物理按键，只会派给前台窗口，
     * 所以只能在前台窗口这一层拦。
     *
     * 只在按下（且不是自动重复）时调一次，抬起直接吃掉；不接住时返回 false，交还系统照常调媒体音量。
     */
    private fun handleVolumeKey(event: KeyEvent): Boolean {
        if (!CallVolumeKeys.isVolumeKey(event.keyCode)) return false
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return false
        val adjust = CallVolumeKeys.adjust(inCall = CallVolumeGate.active(), keyCode = event.keyCode) ?: return false
        val manager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return try {
            manager.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL, adjust, AudioManager.FLAG_SHOW_UI)
            DiagLog.i(
                TAG,
                "通话中按音量键：调到通话音量 ${if (adjust > 0) "加" else "减"}，现在 " +
                    "${manager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}/" +
                    "${manager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)}",
            )
            true
        } catch (e: RuntimeException) {
            DiagLog.w(TAG, "通话中按音量键没调成（${e.javaClass.simpleName}：${e.message}），交还系统")
            false
        }
    }

    /**
     * 返回键：设置页、投屏页都回首页；投屏时连接保持，可以再回到投屏画面。
     *
     * android4-support 分支：安卓 4.x 没有 OnBackPressedDispatcher / 预测性返回，只能走这个旧回调。
     * lint 的 GestureBackNavigation 是针对新系统的提醒，这里按设计忽略。
     */
    @Deprecated("安卓 4.x 上没有 OnBackPressedDispatcher")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        when (screen) {
            Screen.SETTINGS -> closeSettings()
            Screen.PROJECTION -> {
                screen = Screen.HOME
                renderCurrent()
            }
            Screen.HOME -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        if (BootStart.isBootLaunch(intent)) {
            // 只走外置蓝牙无线：开机不等插线、不发起有线会话；无线自动回连由无线调度自行处理。
            DiagLog.i(TAG, "开机启动：走外置蓝牙无线，不等待插线")
        } else if (intent?.action == BootStartPolicy.ACTION_SHOW_PROJECTION) {
            DiagLog.i(TAG, "开机静默连接：手机连上了，界面带到前台")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            // 无线连接/车机主动拨号前申请的权限：给了就接着开始。
            WirelessStartFlow.REQUEST_CODE -> wirelessStart.onPermissionResult()
            // 设置页「补全手机蓝牙配对」申请的权限。
            SettingsView.REQ_LE_PAIRING -> settingsView?.onPermissionResult()
        }
    }

    @Deprecated("安卓 4.x 上没有 Activity Result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // 设置页「导出日志」：系统「另存为」界面选完目录回来，把日志写进去。
        if (requestCode == LogExport.REQ_SAVE) {
            val uri = if (resultCode == RESULT_OK) data?.data else null
            Toast.makeText(this, LogExport.finishSave(this, uri), Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        const val TAG = "OpenHC-App"
    }
}
