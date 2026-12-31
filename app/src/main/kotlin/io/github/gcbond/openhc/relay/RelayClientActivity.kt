package io.github.gcbond.openhc.relay

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.projection.SystemBars
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.platform.input.HandKeyBridge
import io.github.gcbond.openhc.platform.media.AudioFocusController
import io.github.gcbond.openhc.platform.media.AudioFocusPolicy
import io.github.gcbond.openhc.platform.media.AudioPlayer
import io.github.gcbond.openhc.platform.media.AudioTuning
import io.github.gcbond.openhc.platform.media.AudioUsage
import io.github.gcbond.openhc.platform.media.MediaKeyForwarder
import io.github.gcbond.openhc.platform.media.MediaKeySession
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.RelayPreferences
import java.util.concurrent.ConcurrentHashMap

/**
 * 车机瘦客户端（接收端）界面。交互对齐原生车机投屏：
 * - 收到画面 → 全屏显示画面（隐藏控制层，不黑屏）；
 * - 投屏中按返回 → 显示「停止 / 回到投屏画面」控制层（不直接退出）；
 * - 控制层再按返回 / 点停止 → 断开并回到「接收等待页」；
 * - 还没收到画面时，显示“等待投屏输入…”+停止（也不黑屏）。
 */
class RelayClientActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var rootView: FrameLayout
    private lateinit var view: SurfaceView
    private lateinit var overlay: LinearLayout
    private lateinit var overlayText: TextView
    private lateinit var resumeBtn: Button
    private lateinit var decoder: VideoDecoder
    private lateinit var client: RelayClient
    /** 按渠道（RelayProtocol.ROUTE_*）各一个播放器：媒体/导航/通话/提示/铃声分开出声，音量档各走各的。 */
    private val players = ConcurrentHashMap<Int, RoutePlayer>()
    private val codecByRoute = ConcurrentHashMap<Int, Int>()
    /** PCM 字节序：0=小端/未知，1=大端（随 CONFIG 帧过来）。 */
    private val byteOrderByRoute = ConcurrentHashMap<Int, Int>()
    /** 每个渠道已收音频包计数：只用来给前几包做载荷特征诊断日志，避免刷屏。 */
    private val audioPacketCountByRoute = ConcurrentHashMap<Int, Int>()
    /** 音频焦点：接收端自己向车机要焦点，让车机自带的收音机/音乐暂停（中转模式没有把车机焦点回传给手机的通道）。 */
    private var audioFocus: AudioFocusController? = null
    /** 各用途当前该用的音量（焦点压低/静音时由音频焦点线程下发）。 */
    private val volumes = ConcurrentHashMap<AudioUsage, Float>()
    /** 方向盘、媒体键：接收端收键后经中转协议回传给中转手机，注入 HiCar。 */
    private val keyForwarder = MediaKeyForwarder()
    private var keySession: MediaKeySession? = null
    /** 原厂车机（Chery T1A）方向盘按键走系统 handkey_service，不走标准 KeyEvent。 */
    private var handKey: HandKeyBridge? = null
    private var prepared = false
    private var videoW = 0
    private var videoH = 0
    private var startedHost: String? = null
    private var showingFrame = false
    private var userWantsControl = false

    /** 中转端停止/断开时由 MainActivity 广播过来，让本页立刻退出（兜底：STOP 控制帧可能因连接关闭丢失）。 */
    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_RELAY_STOPPED -> finish()
                ACTION_RELAY_HOME -> goReceiverHome()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyImmersive()
        val prefs = RelayPreferences(this)

        val root = FrameLayout(this)
        rootView = root
        view = SurfaceView(this)
        root.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xF0121318.toInt())
            setPadding(48, 48, 48, 48)
        }
        overlayText = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            text = "等待投屏输入…"
        }
        overlay.addView(overlayText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        resumeBtn = Button(this).apply {
            text = "回到投屏画面"
            visibility = View.GONE
            setOnClickListener { userWantsControl = false; showFrameInternal() }
        }
        val stopBtn = Button(this).apply {
            text = "停止"
            setOnClickListener { stopAndExit() }
        }
        btnRow.addView(resumeBtn)
        btnRow.addView(stopBtn)
        overlay.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = 24; gravity = Gravity.CENTER_HORIZONTAL
        })
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        applyImmersive()
        audioFocus = AudioFocusController(this, FocusListener())
        ContextCompat.registerReceiver(
            this,
            stopReceiver,
            IntentFilter().apply {
                addAction(ACTION_RELAY_STOPPED)
                addAction(ACTION_RELAY_HOME)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        decoder = VideoDecoder(object : VideoDecoder.Listener {
            override fun onVideoSizeChanged(width: Int, height: Int) {
                main.post {
                    videoW = width; videoH = height
                    if (width > 0 && height > 0) {
                        fitVideo(width, height)
                        if (!userWantsControl) showFrameInternal()
                    }
                }
            }
            override fun onDecoderUnavailable(detail: String) {
                main.post { overlayText.text = "解码不可用：$detail" }
            }
        })
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = decoder.setSurface(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = decoder.setSurface(holder.surface)
            override fun surfaceDestroyed(holder: SurfaceHolder) = decoder.setSurface(null)
        })
        view.setOnTouchListener { _, e -> handleTouch(e); true }

        val host = intent.getStringExtra("relay_ip") ?: prefs.serverIp
        startClient(host.ifEmpty { "192.168.43.1" })
    }

    /** 按视频原始比例完整放进屏幕（center-inside：取较小缩放，整幅居中、不变形、不裁切，两侧/上下留黑边）。 */
    private fun fitVideo(vw: Int, vh: Int) {
        if (vw <= 0 || vh <= 0) return
        val dm = resources.displayMetrics
        val scale = minOf(dm.widthPixels.toFloat() / vw, dm.heightPixels.toFloat() / vh)
        val w = (vw * scale).toInt().coerceAtLeast(1)
        val h = (vh * scale).toInt().coerceAtLeast(1)
        view.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    /** 有画面：隐藏控制层，显示全屏画面。 */
    private fun showFrameInternal() {
        showingFrame = true
        overlay.visibility = View.GONE
    }

    /** 投屏中按返回：显示「停止 / 回到投屏画面」控制层。 */
    private fun showControl() {
        showingFrame = false
        overlay.visibility = View.VISIBLE
        overlayText.text = "投屏中"
        resumeBtn.visibility = View.VISIBLE
    }

    private fun stopAndExit() {
        if (::client.isInitialized) client.stopRemoteAndClose()
        finish()
    }

    /** 中转端点了「车机」图标：接收端回到本机桌面，并让中转端重启一次投屏（手机暂停后只能靠重新连接恢复画面）。 */
    private fun goReceiverHome() {
        sendBroadcast(Intent(ACTION_RELAY_PAUSED).setPackage(packageName))
        try {
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            moveTaskToBack(true)
        }
        finish()
    }

    override fun onResume() {
        super.onResume()
        // 从桌面回来时重新铺满：沉浸式标记在退后台后会丢，否则上下露出系统栏。
        applyImmersive()
        openKeySession()
        val bridge = handKey ?: HandKeyBridge { state, code -> onHandKey(state, code) }.also { handKey = it }
        bridge.start()
    }

    override fun onPause() {
        handKey?.stop()
        closeKeySession()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 弹框、通知栏、从桌面回来等场景系统会把右侧系统栏重新放出来，拿回焦点时立刻再藏一次。
        if (hasFocus) applyImmersive()
    }

    /** 隐藏车机右侧的系统栏/导航栏（部分 Android 4.4 车机 ROM 需要 FLAG_FULLSCREEN 和沉浸标志一起下）。 */
    private fun applyImmersive() {
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (::rootView.isInitialized) {
            SystemBars.hide(window, rootView, fullScreen = true)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                )
        }
    }

    private fun startClient(host: String) {
        if (host.isEmpty()) return
        if (startedHost == host && ::client.isInitialized) return
        if (::client.isInitialized) client.close()
        startedHost = host
        val port = RelayPreferences(this).port
        main.post { overlayText.text = "已连接中转设备 $host，等待投屏输入…" }
        client = RelayClient(
            host, port,
            onVideo = { bytes, length, ptsUs ->
                if (!prepared) { decoder.prepare(1920, 1080, 60); prepared = true }
                // RelayClient 在读线程上复用视频缓冲，VideoDecoder 会在返回前复制进自己的池，安全。
                decoder.queueAccessUnit(bytes, 0, length, ptsUs)
                if (!userWantsControl && !showingFrame) main.post { showFrameInternal() } // 用户主动看控制页时不被帧打断
            },
            onAudioConfig = { route, codec, sr, ch, bits, be ->
                players.remove(route)?.close()
                byteOrderByRoute[route] = be
                audioPacketCountByRoute[route] = 0
                val enc = if (codec == 1) AudioPlayer.Encoding.AAC else AudioPlayer.Encoding.PCM_16
                // 网络音频到达抖动大：不用本地低延迟小缓冲，改成大缓冲吸收抖动（否则 40ms 音轨一抖就放空卡顿）。
                val base = AudioPreferences(this).playbackTuning()
                val tuning = AudioTuning(
                    startMillis = base.startMillis,
                    targetMillis = base.targetMillis,
                    maxMillis = base.maxMillis,
                    trimHoldMillis = base.trimHoldMillis,
                    trimSpacingMillis = base.trimSpacingMillis,
                    trimStepMillis = base.trimStepMillis,
                    startWindowMillis = base.startWindowMillis,
                    trackMillis = RELAY_AUDIO_TRACK_MILLIS,
                    extraDelayMillis = base.extraDelayMillis,
                    cushionMillis = RELAY_AUDIO_CUSHION_MILLIS,
                    lowLatency = false,
                    mediaStream = base.mediaStream,
                    navigationStream = base.navigationStream,
                    callStream = base.callStream,
                    callQuieterDb = base.callQuieterDb,
                    navigationGainDb = base.navigationGainDb,
                )
                val rp = RoutePlayer(route)
                rp.player = AudioPlayer(
                    AudioPlayer.Format(sr, ch.coerceIn(1, 2), enc),
                    listener = rp,
                    tuning = tuning,
                    usage = rp.usage,
                )
                volumes[rp.usage]?.let { rp.player.setVolume(it) }
                players[route] = rp
                codecByRoute[route] = codec
                val order = if (be == 1) "大端" else "小端"
                Log.i(TAG, "建立渠道播放器：${RelayProtocol.routeFromCode(route).label}，${sr}Hz/${ch}声道/${bits}位/$enc/$order")
            },
            onAudio = { route, bytes, _ ->
                val p = players[route]?.player
                if (p != null) {
                    val count = (audioPacketCountByRoute[route] ?: 0)
                    if (count < 2) dumpAudioProbe(route, codecByRoute[route] == 1, bytes)
                    audioPacketCountByRoute[route] = count + 1
                    val be = byteOrderByRoute[route] == 1
                    if (codecByRoute[route] == 1) p.queueAac(bytes, 0, bytes.size) else p.queuePcm(bytes, 0, bytes.size, be)
                }
            },
            onRemoteControl = { cmd ->
                when (cmd) {
                    // 中转端点了停止：退出投屏、回到接收首页，不卡在最后一帧。
                    RelayProtocol.CMD_REMOTE_STOP -> main.post { finish() }
                    // 中转端点了「车机」图标：接收端回到本机桌面，连接保持。
                    RelayProtocol.CMD_REMOTE_HOME -> main.post { goReceiverHome() }
                }
            },
            log = { Log.i(TAG, it) },
        )
        keyForwarder.ready = true
        client.start()
    }

    private fun handleTouch(e: MotionEvent) {
        if (!::client.isInitialized || videoW <= 0 || videoH <= 0 || view.width <= 0 || view.height <= 0) return
        val action = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> HiSightInput.Touch.Action.DOWN
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> HiSightInput.Touch.Action.UP
            else -> HiSightInput.Touch.Action.MOVE
        }
        val x = (e.x / view.width * videoW).toInt().coerceIn(0, videoW - 1)
        val y = (e.y / view.height * videoH).toInt().coerceIn(0, videoH - 1)
        client.sendInput(HiSightInput.Touch(action, listOf(HiSightInput.Point(0, x, y)), videoW, videoH))
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(stopReceiver) } catch (_: IllegalArgumentException) {}
        keyForwarder.ready = false
        handKey?.stop()
        handKey = null
        closeKeySession()
        if (::client.isInitialized) client.close()
        decoder.close()
        for (p in players.values) p.close()
        players.clear()
        audioFocus?.close()
        audioFocus = null
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // 画面中 → 显示控制层（不退出）；控制层/等待中 → 停止并回到接收等待页。
        if (showingFrame) { userWantsControl = true; showControl() } else stopAndExit()
    }

    // ---------------- 方向盘、媒体键：接收端收键 → 经中转协议回传给中转手机 → 注入 HiCar ----------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        return forwardMediaKey(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        return forwardMediaKey(event) || super.onKeyUp(keyCode, event)
    }

    /** 处理一个媒体键事件：是媒体键时转发并吃掉（返回 true），其他键交还系统。 */
    private fun forwardMediaKey(event: KeyEvent): Boolean {
        val down = when (event.action) {
            KeyEvent.ACTION_DOWN -> true
            KeyEvent.ACTION_UP -> false
            else -> return false
        }
        if (event.keyCode !in MediaKeyForwarder.KEY_CODES) return false
        val result = keyForwarder.onKey(event.keyCode, down, event.repeatCount, event.eventTime)
        if (event.repeatCount == 0) {
            Log.i(TAG, "收到 ${MediaKeyForwarder.label(event.keyCode)} ${if (down) "按下" else "抬起"}：${result.note}")
        }
        for (key in result.keys) sendKey(key)
        return result.handled
    }

    private fun sendKey(key: HiSightInput.Key) {
        if (!::client.isInitialized) return
        Log.i(TAG, "回传媒体键给中转手机：${MediaKeyForwarder.label(key.keyCode)} ${if (key.action == HiSightInput.Key.Action.DOWN) "按下" else "抬起"}")
        client.sendInput(key)
    }

    /**
     * 原厂车机 handkey_service 回调的方向盘按键：先经 [HandKeyBridge.toAndroidKey] 映射成标准媒体键，
     * 再和窗口媒体键走同一条转发路径回传给中转手机。
     */
    private fun onHandKey(state: Int, privateCode: Int) {
        Log.i(TAG, "车机方向盘原厂按键：state=$state code=$privateCode")
        val androidKey = HandKeyBridge.toAndroidKey(privateCode) ?: return
        val down = state == 1
        val result = keyForwarder.onKey(androidKey, down, 0, SystemClock.uptimeMillis())
        for (key in result.keys) sendKey(key)
    }

    /** 安卓 5.0 起建媒体按钮会话：投屏页退到后台时方向盘键也派给我们（4.x 只能在页面前台时由窗口收键）。 */
    private fun openKeySession() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP || keySession != null) return
        keySession = try {
            MediaKeySession(this, "OpenHC-Relay", keySessionListener)
        } catch (e: RuntimeException) {
            Log.w(TAG, "建媒体按钮会话失败（${e.javaClass.simpleName}：${e.message}）")
            null
        }
    }

    private fun closeKeySession() {
        keySession?.close()
        keySession = null
    }

    private val keySessionListener = object : MediaKeySession.Listener {
        override fun onMediaKey(event: KeyEvent): Boolean = forwardMediaKey(event)

        override fun onCommand(command: MediaKeyForwarder.Command) {
            val result = keyForwarder.onCommand(command)
            Log.i(TAG, "收到播放控制命令 ${MediaKeyForwarder.label(command.keyCode)}：${result.note}")
            for (key in result.keys) sendKey(key)
        }
    }

    // ---------------- 音频焦点：向车机申请/放开，车机自带音乐让位 ----------------

    private inner class FocusListener : AudioFocusController.Listener {
        override fun onVolume(usage: AudioUsage, volume: Float) {
            volumes[usage] = volume
            for (p in players.values) if (p.usage == usage) p.applyVolume(volume)
        }

        /** 中转协议没有回传音频焦点的通道：只在本机处理，不告诉手机。 */
        override fun onPhoneChange(change: AudioFocusPolicy.PhoneChange) {}

        override fun onLog(message: String) {
            Log.i(TAG, message)
        }
    }

    /** 一个渠道的播放器：跟着播放器的「开始出声 / 放空」向音频焦点控制报这一路在不在响。 */
    private inner class RoutePlayer(val route: Int) : AudioPlayer.Listener {
        val usage: AudioUsage = usageOfRoute(route)
        lateinit var player: AudioPlayer
        private var sounding = false

        override fun onAudioPlayerEvent(event: AudioPlayer.Event) {
            when (event) {
                is AudioPlayer.Event.Started, is AudioPlayer.Event.Resumed -> {
                    sound(true)
                    Log.i(TAG, "音频[${usage.label}] ${event}")
                }
                is AudioPlayer.Event.Starved -> {
                    sound(false)
                    val stat = if (::player.isInitialized) {
                        "（削峰丢 ${player.trimmedMillis}ms，积压丢 ${player.droppedMillis}ms，队列 ${player.queuedMillis}ms）"
                    } else ""
                    Log.w(TAG, "音频[${usage.label}] ${event} $stat")
                }
                is AudioPlayer.Event.Dropped -> {
                    Log.w(TAG, "音频[${usage.label}] ${event}")
                }
                is AudioPlayer.Event.TrackReady, is AudioPlayer.Event.OutputFormat -> {
                    Log.i(TAG, "音频[${usage.label}] ${event}")
                }
                is AudioPlayer.Event.Failed -> {
                    if (event.fatal) sound(false)
                    Log.e(TAG, "音频[${usage.label}] ${event}")
                }
                else -> Unit
            }
        }

        @Synchronized
        private fun sound(on: Boolean) {
            if (on == sounding) return
            sounding = on
            val focus = audioFocus ?: return
            if (on) focus.soundStarted(usage) else focus.soundStopped(usage)
        }

        fun applyVolume(volume: Float) = player.setVolume(volume)

        fun close() {
            sound(false)
            player.close()
        }
    }

    /** 渠道 → 音轨用途：决定播放器按哪一档音量/输出路径出声（与普通车机模式一致）。 */
    private fun usageOfRoute(route: Int): AudioUsage = when (route) {
        RelayProtocol.ROUTE_NAVIGATION -> AudioUsage.NAVIGATION
        RelayProtocol.ROUTE_VOICE -> AudioUsage.ASSISTANT
        RelayProtocol.ROUTE_CALL -> AudioUsage.CALL
        RelayProtocol.ROUTE_RINGTONE -> AudioUsage.RINGTONE
        else -> AudioUsage.MEDIA
    }

    /**
     * 前两包音频载荷特征诊断：打前 16 字节 hex、是否 ADTS(AAC) 头、PCM 字节序差分倾向。
     * 用来在中转端日志被隔离时，在可读的接收端侧定性：源到底是 PCM 还是 AAC、大小端，避免把错位样本当成持续磁噪。
     */
    private fun dumpAudioProbe(route: Int, isAac: Boolean, bytes: ByteArray) {
        val label = RelayProtocol.routeFromCode(route).label
        val n = minOf(16, bytes.size)
        val hex = buildString {
            for (i in 0 until n) append(String.format("%02x ", bytes[i].toInt() and 0xFF))
        }
        val adts = bytes.size >= 2 && (bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xF0) == 0xF0
        val orderHint = if (isAac) "AAC" else pcmOrderHint(bytes)
        Log.i(TAG, "音频探测[$label] 长度${bytes.size} AAC=$isAac ADTS=$adts 序向=$orderHint 前16: $hex")
    }

    /** 按 16 位采样差分比较大/小端哪一侧更平滑，给出字节序倾向（忽略声道交错，只看趋势）。 */
    private fun pcmOrderHint(bytes: ByteArray): String {
        val frame = 2
        val usable = bytes.size - bytes.size % frame
        if (usable < 8) return "样本不足"
        fun readSample(o: Int, big: Boolean): Int {
            val hi = if (big) bytes[o].toInt() else bytes[o + 1].toInt()
            val lo = if (big) bytes[o + 1].toInt() else bytes[o].toInt()
            return ((hi and 0xFF) shl 8) or (lo and 0xFF)
        }
        fun diff(big: Boolean): Double {
            var prev = readSample(0, big)
            var sum = 0.0
            var k = 0
            var i = frame
            while (i + frame <= usable) {
                val cur = readSample(i, big)
                sum += Math.abs(cur - prev)
                prev = cur; k++; i += frame
            }
            return if (k == 0) 0.0 else sum / k
        }
        val le = diff(false); val be = diff(true)
        return when {
            le < be * 0.9 -> "小端倾向"
            be < le * 0.9 -> "大端倾向"
            else -> "不确定(le=${le.toInt()}/be=${be.toInt()})"
        }
    }

    companion object {
        const val TAG = "OpenHC-RelayClient"

        /** 中转端停止/断开时发给接收端投屏页的广播，让它在 STOP 帧丢失时也能退出。 */
        const val ACTION_RELAY_STOPPED = "io.github.gcbond.openhc.relay.RELAY_STOPPED"

        /** 点「车机」图标时发给接收端投屏页的广播：回设备桌面。 */
        const val ACTION_RELAY_HOME = "io.github.gcbond.openhc.relay.RELAY_HOME"

        /** 点「车机」回桌面：通知主界面标记投屏已暂停，等回前台时再重启投屏恢复画面。 */
        const val ACTION_RELAY_PAUSED = "io.github.gcbond.openhc.relay.RELAY_PAUSED"

        /** 网络中转多垫一点，抗抖动不放空（同普通模式无线垫底）。 */
        const val RELAY_AUDIO_CUSHION_MILLIS = 300

        /** 网络音频的 AudioTrack 自身缓冲：比本地低延迟的 40ms 大，吸收到达抖动。 */
        const val RELAY_AUDIO_TRACK_MILLIS = 160
    }
}
