package io.github.gcbond.openhc.ui

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import io.github.gcbond.openhc.MainActivity
import io.github.gcbond.openhc.settings.AppLog
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.startup.BootStart

/**
 * 桌面悬浮小圆点：可拖动，点击回到 OpenHC 首页。显隐由设置里的「悬浮圆点」开关控制；
 * 只要本应用界面在前台使用，圆点就一律隐藏，退到后台（桌面/其他应用）才按开关显示。
 *
 * 悬浮窗类型：安卓 8.0（API 26）起旧的 [WindowManager.LayoutParams.TYPE_PHONE] 被系统拒绝，
 * 必须用 [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY]，且要先拿到悬浮窗授权；
 * 安卓 6.0 以下没有 canDrawOverlays 接口，沿用 TYPE_PHONE 即可。
 */
internal object FloatingDot {

    private const val TAG = "OpenHC-Floating"
    // 外圆与桌面自带的小圆点对齐（约 40dp），图标随外圆等比缩小。
    private const val DOT_DP = 40f
    private const val ICON_DP = 18f
    private const val DRAG_THRESHOLD_DP = 6f

    /** 背景透明度（0~255），比实心略透，透出底下桌面。 */
    private const val FILL_ALPHA = 0xD9
    private const val STROKE_ALPHA = 0xCC

    private var windowManager: WindowManager? = null
    private var dot: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null

    /** 按设置开关和应用是否在前台使用，同步圆点显隐：前台使用时隐藏，退到后台按开关显示。 */
    fun sync(context: Context, inApp: Boolean) {
        val settings = AppSettings(context)
        if (settings.floatingDot && !inApp) {
            show(context)
        } else {
            hide(context)
        }
    }

    private fun show(context: Context) {
        if (dot != null) return
        // 必须用应用上下文取 WindowManager、构造 View：若用 Activity 上下文，悬浮窗 token 会挂在
        // MainActivity 上，Activity 一退到后台就被系统置 GONE，圆点只在 OpenHC 前台可见。
        // 应用上下文的全局 WindowManager 给系统窗口分配独立 token，与 Activity 生命周期解耦，后台常驻。
        val app = context.applicationContext
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val size = app.dp(DOT_DP)
        val container = FrameLayout(app).apply {
            background = circleBackground(app)
            isClickable = true
        }
        val iconSize = app.dp(ICON_DP)
        container.addView(
            IconView(app, Glyphs.Monitor, Palette.OnAccent, iconSize),
            FrameLayout.LayoutParams(iconSize, iconSize).apply { gravity = Gravity.CENTER },
        )

        val dm = app.resources.displayMetrics
        // API 26+ 用应用悬浮窗类型并先校验授权；旧系统没有悬浮窗授权开关，用电话级窗口类型。
        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!BootStart.canDrawOverlays(app)) {
                AppLog.w(TAG, "没有悬浮窗授权，圆点不添加")
                return
            }
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val layout = WindowManager.LayoutParams(
            size, size,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        )
        // 默认摆在屏幕正中间；位置记下，拖动时在这基础上改。
        layout.gravity = Gravity.TOP or Gravity.START
        layout.x = (dm.widthPixels - size) / 2
        layout.y = (dm.heightPixels - size) / 2
        params = layout

        container.setOnTouchListener(touchListener(app))
        try {
            wm.addView(container, layout)
            dot = container
        } catch (e: Throwable) {
            AppLog.e(TAG, "悬浮圆点添加失败", e)
        }
    }

    internal fun hide(context: Context) {
        val container = dot ?: return
        try {
            windowManager?.removeView(container)
        } catch (e: Throwable) {
            AppLog.w(TAG, "悬浮圆点移除失败：${e.message}")
        }
        dot = null
        params = null
    }

    private fun circleBackground(context: Context): GradientDrawable {
        val drawable = GradientDrawable()
        drawable.shape = GradientDrawable.OVAL
        // 背景取浅蓝（与应用图标底色一致）并压一点透明度，透出底下桌面；描边白色半透明。
        val fill = 0xFF64B5F6.toInt()
        drawable.setColor(android.graphics.Color.argb(FILL_ALPHA,
            android.graphics.Color.red(fill), android.graphics.Color.green(fill), android.graphics.Color.blue(fill)))
        drawable.setStroke(context.dp(1.5f), android.graphics.Color.argb(STROKE_ALPHA, 255, 255, 255))
        return drawable
    }

    private fun touchListener(context: Context): View.OnTouchListener {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        return View.OnTouchListener { _, event ->
            val layout = params ?: return@OnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = layout.x
                    startY = layout.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!moved && (Math.abs(dx) > context.dp(DRAG_THRESHOLD_DP) ||
                            Math.abs(dy) > context.dp(DRAG_THRESHOLD_DP))) {
                        moved = true
                    }
                    if (moved) {
                        layout.x = startX + dx.toInt()
                        layout.y = startY + dy.toInt()
                        dot?.let { windowManager?.updateViewLayout(it, layout) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) openApp(context)
                    true
                }
                else -> false
            }
        }
    }

    private fun openApp(context: Context) {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        try {
            context.startActivity(intent)
        } catch (e: Throwable) {
            AppLog.e(TAG, "打开首页失败", e)
        }
    }
}
