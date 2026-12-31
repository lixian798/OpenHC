package io.github.gcbond.openhc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.gcbond.openhc.connection.BluetoothChannel
import io.github.gcbond.openhc.connection.ConnectDevice
import io.github.gcbond.openhc.platform.wifi.WifiStatus
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.wireless.PhoneLabel
import io.github.gcbond.openhc.wireless.WirelessPermissionCheck
import io.github.gcbond.openhc.wireless.WirelessPermissions

// 首页三栏仪表盘：本机状态 / 连接 / 连接前自检。
// 配色以深蓝为主（浅色主题有对应的蓝白配色），不改动设置页等其它页面。

internal object HomePalette {
    private fun p(dark: Int, light: Int): Int = if (Palette.dark) dark else light

    val PageTop: Int get() = p(0xFF061426.toInt(), 0xFFEEF4FF.toInt())
    val PageBottom: Int get() = p(0xFF0A2142.toInt(), 0xFFE3EDFC.toInt())

    val Card: Int get() = p(0xFF0E2342.toInt(), 0xFFFFFFFF.toInt())
    val CardBottom: Int get() = p(0xFF0B1B34.toInt(), 0xFFF7FAFF.toInt())
    val CardBorder: Int get() = p(0xFF234C82.toInt(), 0xFFC9DBF5.toInt())

    val Panel: Int get() = p(0xFF0A1A31.toInt(), 0xFFF2F7FF.toInt())
    val PanelBorder: Int get() = p(0xFF1D3D68.toInt(), 0xFFD7E4F7.toInt())

    val Text: Int get() = p(0xFFEAF3FF.toInt(), 0xFF0F172A.toInt())
    val TextSoft: Int get() = p(0xFFC6D8F2.toInt(), 0xFF27405F.toInt())
    val Muted: Int get() = p(0xFF8FA8C8.toInt(), 0xFF5B6B82.toInt())
    val Accent: Int get() = p(0xFF4DA3FF.toInt(), 0xFF1D4ED8.toInt())

    val Primary: Int get() = p(0xFF2E7BFF.toInt(), 0xFF2563EB.toInt())
    val PrimaryDark: Int get() = p(0xFF1E5FD8.toInt(), 0xFF1D4ED8.toInt())
    val SecondaryBg: Int get() = p(0xFF16355F.toInt(), 0xFFE7EFFC.toInt())
    val SecondaryBorder: Int get() = p(0xFF2B5C9E.toInt(), 0xFFB9CCE9.toInt())
    val SecondaryText: Int get() = p(0xFFDCEBFF.toInt(), 0xFF183A66.toInt())

    val Positive: Int get() = p(0xFF2DE1A0.toInt(), 0xFF16A34A.toInt())
    val PositiveBg: Int get() = p(0xFF0E332E.toInt(), 0xFFE9F9F2.toInt())
    val PositiveBorder: Int get() = p(0xFF1E6B5B.toInt(), 0xFF9ADCC2.toInt())

    val Warn: Int get() = p(0xFFF6B94A.toInt(), 0xFF9A6200.toInt())
    val WarnBg: Int get() = p(0xFF3A2B12.toInt(), 0xFFFFF6E0.toInt())
    val WarnBorder: Int get() = p(0xFF8A6526.toInt(), 0xFFF2C76B.toInt())

    val Divider: Int get() = p(0xFF1D3A61.toInt(), 0xFFDCE6F4.toInt())
    val TopPill: Int get() = p(0xFF0E2342.toInt(), 0xFFFFFFFF.toInt())
    val BlueChipBg: Int get() = p(0xFF14335F.toInt(), 0xFFE3EDFD.toInt())
    val BlueChipBorder: Int get() = p(0xFF2A5A99.toInt(), 0xFFB9CCE9.toInt())
    val OnPrimary: Int get() = Color.WHITE
}

/** 连接前自检的一行。 */
internal data class HomeCheckItem(
    val label: String,
    val value: String,
    val ok: Boolean,
)

/** 首页三栏要显示的本机数据快照（每次重画时重新采集）。 */
internal data class HomeSnapshot(
    val systemVersion: String,
    val bluetoothOk: Boolean,
    val bluetoothText: String,
    val bluetoothAddress: String?,
    val wifiOn: Boolean,
    val wifiText: String,
    val lastPhoneLabel: String?,
    val permissionsOk: Boolean,
    val missingPermissions: Int,
    val identityLoaded: Boolean,
    val checks: List<HomeCheckItem>,
    val passed: Int,
    val allOk: Boolean,
    val channelText: String,
) {
    val total: Int get() = checks.size
}

internal fun collectHomeSnapshot(
    context: Context,
    identityLoaded: Boolean,
    prefs: WirelessPreferences,
    devices: List<ConnectDevice>,
): HomeSnapshot {
    val app = context.applicationContext
    val external = BluetoothChannel.isExternal(app)
    val starting = BluetoothChannel.externalStarting(app)
    val btReady = BluetoothChannel.ready(app)
    val btOk = btReady && !starting
    val btText = when {
        external -> if (btReady) "外置已就绪" else "未就绪"
        starting -> "初始化中"
        btReady -> "已开启"
        else -> "未开启"
    }

    val address = try {
        BluetoothChannel.address(app)
    } catch (_: Exception) {
        null
    }
    val wifiOn = try {
        WifiStatus.read(app).wifiEnabled
    } catch (_: RuntimeException) {
        false
    }
    val wifiText = when {
        wifiOn -> "已开启"
        prefs.carHotspot -> "未开启"
        else -> "自动开启"
    }
    // 走应用自己开热点 / 直连时，WiFi 开关由连接流程接管，不算失败项；
    // 用「车机自带热点」时才要求车机 WiFi 已经打开。
    val wifiOk = wifiOn || !prefs.carHotspot

    val lastPhone = prefs.lastPhone
    val lastLabel = devices.firstOrNull { it.lastUsed }?.label
        ?: lastPhone?.let { PhoneLabel.of(app, it) }

    val missing = try {
        WirelessPermissions.missing(Build.VERSION.SDK_INT) { WirelessPermissionCheck.granted(app, it) }
    } catch (_: RuntimeException) {
        emptyList()
    }
    val permOk = missing.isEmpty()
    val permText = if (permOk) "已授权" else "缺 ${missing.size} 项"
    val identityText = if (identityLoaded) "已加载" else "未加载"

    val checks = listOf(
        HomeCheckItem("蓝牙", btText, btOk),
        HomeCheckItem("蓝牙地址", address ?: "未读取", address != null),
        HomeCheckItem("WiFi", wifiText, wifiOk),
        HomeCheckItem("权限", permText, permOk),
        HomeCheckItem("身份参数", identityText, identityLoaded),
    )
    val passed = checks.count { it.ok }
    return HomeSnapshot(
        systemVersion = "Android ${Build.VERSION.RELEASE}",
        bluetoothOk = btOk,
        bluetoothText = btText,
        bluetoothAddress = address,
        wifiOn = wifiOn,
        wifiText = wifiText,
        lastPhoneLabel = lastLabel,
        permissionsOk = permOk,
        missingPermissions = missing.size,
        identityLoaded = identityLoaded,
        checks = checks,
        passed = passed,
        allOk = passed == checks.size,
        channelText = if (external) "外置蓝牙 · USB 接收器" else "系统蓝牙",
    )
}

/** 整页背景：上深下浅的蓝色渐变（浅色主题为蓝白渐变）。 */
internal fun Context.homePageBackground(): GradientDrawable = GradientDrawable(
    GradientDrawable.Orientation.TOP_BOTTOM,
    intArrayOf(HomePalette.PageTop, HomePalette.PageBottom),
)

/** 首页三栏卡的底板：蓝色渐变 + 细描边。 */
internal fun Context.homeCardBackground(): GradientDrawable = GradientDrawable(
    GradientDrawable.Orientation.TOP_BOTTOM,
    intArrayOf(HomePalette.Card, HomePalette.CardBottom),
).apply {
    cornerRadius = dp(20f).toFloat()
    setStroke(dp(1f), HomePalette.CardBorder)
}

/**
 * 三栏里的一张卡片。内容用 MATCH_PARENT 填满卡片，内部可以用 weight 把底部信息推到最下面。
 * [minHeightPx] 保证同排三张卡至少和屏幕剩余高度一样高，行高不够时由内容撑开、整页可滚动。
 */
internal fun Context.homeCard(
    content: LinearLayout,
    minHeightPx: Int = 0,
    centerVertically: Boolean = false,
    tight: Boolean = false,
): LinearLayout {
    val pad = if (tight) 16f else 22f
    return LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (centerVertically) gravity = Gravity.CENTER_VERTICAL
        background = homeCardBackground()
        setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
        this.minimumHeight = minHeightPx
        addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }
}

/** 一行小圆点：状态指示。 */
internal fun Context.homeDot(color: Int, sizeDp: Float = 7f): View = View(this).apply {
    background = roundedBackground(color, sizeDp / 2f)
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
}

/** 圆角小标签。 */
internal fun Context.homeBadge(
    text: String,
    fg: Int,
    bg: Int,
    border: Int? = null,
    sizeSp: Float = 11f,
): TextView = textView(text, sizeSp = sizeSp, color = fg, bold = true).apply {
    gravity = Gravity.CENTER
    background = roundedBackground(bg, 10f, border, 1f)
    setPadding(dp(9f), dp(3f), dp(9f), dp(3f))
    maxLines = 1
}

/** 卡片标题行：左边圆点 + 标题，右边可选标签。 */
internal fun Context.homeCardHeader(
    title: String,
    right: View? = null,
    tight: Boolean = false,
): LinearLayout {
    val row = row().apply { gravity = Gravity.CENTER_VERTICAL }
    row.addView(homeDot(HomePalette.Positive, 7f), LinearLayout.LayoutParams(dp(7f), dp(7f)).apply {
        rightMargin = dp(8f)
    })
    row.addView(
        textView(title, sizeSp = if (tight) 16f else 18f, color = HomePalette.Text, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
    )
    if (right != null) {
        row.addView(right, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(8f)
        })
    }
    return row
}

/** 本机状态 / 自检卡里的一行：图标/圆点 + 名称 + 右侧值。值太长时省略，不把布局撑破。 */
internal fun Context.homeInfoRow(
    glyph: String?,
    label: String,
    value: String,
    valueColor: Int,
    tight: Boolean = false,
    dotColor: Int? = null,
    valueBold: Boolean = true,
): LinearLayout {
    val row = row().apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(if (tight) 5f else 7f), 0, dp(if (tight) 5f else 7f))
    }
    when {
        glyph != null -> row.addView(
            IconView(this, glyph, HomePalette.Muted, dp(15f)),
            LinearLayout.LayoutParams(dp(15f), dp(15f)).apply { rightMargin = dp(8f) },
        )
        dotColor != null -> row.addView(
            homeDot(dotColor, 6f),
            LinearLayout.LayoutParams(dp(6f), dp(6f)).apply { rightMargin = dp(9f) },
        )
    }
    row.addView(
        textView(label, sizeSp = if (tight) 17.28f else 18.72f, color = HomePalette.Muted).apply { maxLines = 1 },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    row.addView(
        textView(value, sizeSp = if (tight) 17.28f else 18.72f, color = valueColor, bold = valueBold).apply {
            gravity = Gravity.RIGHT
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        },
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(8f)
        },
    )
    return row
}

/** 卡片里的分隔细线。 */
internal fun Context.homeDivider(): View = View(this).apply {
    setBackgroundColor(HomePalette.Divider)
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(1f) / 2))
}

/** 自检卡的 5/5 圆形徽章。 */
internal fun Context.homeScoreBadge(passed: Int, total: Int, allOk: Boolean, tight: Boolean = false): LinearLayout {
    val sizeDp = if (tight) 50 else 58
    val sizePx = dp(sizeDp.toFloat())
    val fg = if (allOk) HomePalette.Positive else HomePalette.Warn
    return LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        background = roundedBackground(
            if (allOk) HomePalette.PositiveBg else HomePalette.WarnBg,
            sizeDp / 2f,
            if (allOk) HomePalette.PositiveBorder else HomePalette.WarnBorder,
            1.5f,
        )
        addView(
            textView("$passed/$total", sizeSp = if (tight) 16f else 18f, color = fg, bold = true).apply {
                gravity = Gravity.CENTER
            },
        )
    }.apply {
        layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
    }
}

/** 中间连接卡的状态光环：外圈细线 + 高亮弧 + 中心渐变 + 闪电图标和状态字。 */
internal fun Context.homeStatusRing(
    title: String,
    sizeDp: Int,
): View {
    val frame = FrameLayout(this)
    val sizePx = dp(sizeDp.toFloat())
    frame.addView(StatusRingView(this, sizePx), FrameLayout.LayoutParams(sizePx, sizePx))
    val labels = column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(6f), 0, dp(6f), 0)
    }
    labels.addView(
        IconView(this, Glyphs.Bolt, HomePalette.Accent, dp(24f)),
        LinearLayout.LayoutParams(dp(24f), dp(24f)).apply { gravity = Gravity.CENTER_HORIZONTAL },
    )
    labels.addView(
        textView(title, sizeSp = if (sizeDp <= 118) 15f else 17f, color = HomePalette.Text, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, 0)
            maxLines = 1
        },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        },
    )
    frame.addView(labels, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    frame.layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply { gravity = Gravity.CENTER_HORIZONTAL }
    return frame
}

/** 中间连接卡的「连接方式」可点击胶囊（如：连接方式：车机开热点 ⇄）。 */
internal fun Context.homeModeChip(
    text: String,
    onClick: (() -> Unit)?,
    warn: Boolean = false,
    tight: Boolean = false,
): LinearLayout {
    val row = row().apply {
        gravity = Gravity.CENTER
        background = roundedBackground(
            if (warn) HomePalette.WarnBg else HomePalette.BlueChipBg,
            14f,
            if (warn) HomePalette.WarnBorder else HomePalette.BlueChipBorder,
            1f,
        )
        setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }
    val fg = if (warn) HomePalette.Warn else HomePalette.Accent
    row.addView(
        textView(text, sizeSp = if (tight) 14.4f else 15.6f, color = fg, bold = true).apply { maxLines = 1 },
    )
    if (onClick != null) {
        row.addView(
            IconView(this, Glyphs.Swap, fg, dp(17f)),
            LinearLayout.LayoutParams(dp(17f), dp(17f)).apply { leftMargin = dp(7f) },
        )
    }
    return row
}

/** 顶部「设置」按钮（首页三栏风格）：深蓝底 + 细描边。 */
internal fun Context.homeSettingsButton(onClick: () -> Unit): LinearLayout {
    val row = row().apply {
        background = roundedBackground(HomePalette.Panel, 14f, HomePalette.PanelBorder, 1f)
        setPadding(dp(14f), dp(10f), dp(16f), dp(10f))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }
    row.addView(
        IconView(this, Glyphs.Gear, HomePalette.TextSoft, dp(20f)),
        LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { rightMargin = dp(8f) },
    )
    row.addView(
        textView("设置", sizeSp = 16f, color = HomePalette.Text).apply { maxLines = 1 },
    )
    return row
}

/** 状态光环的绘制控件。只画圆、弧和径向渐变，安卓 4.1 就能跑。 */
private class StatusRingView(
    context: Context,
    private val diameterPx: Int,
) : View(context) {

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2f).toFloat()
        color = HomePalette.Primary
    }
    private val softPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1.5f).toFloat()
        color = withAlpha(HomePalette.Primary, 90)
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(3f).toFloat()
        strokeCap = Paint.Cap.ROUND
        color = HomePalette.Accent
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var shader: Shader? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(diameterPx, diameterPx)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val stroke = context.dp(2f).toFloat()
        val r = minOf(width, height) / 2f - stroke
        if (r <= 0f) return
        val sh = shader ?: RadialGradient(
            cx, cy, r,
            intArrayOf(
                withAlpha(HomePalette.Primary, 110),
                withAlpha(HomePalette.Primary, 42),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.62f, 1f),
            Shader.TileMode.CLAMP,
        ).also { shader = it }
        fillPaint.shader = sh
        canvas.drawCircle(cx, cy, r, fillPaint)
        canvas.drawCircle(cx, cy, r, ringPaint)
        canvas.drawCircle(cx, cy, r - context.dp(9f), softPaint)
        rect.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(rect, -135f, 96f, false, arcPaint)
        arcPaint.color = withAlpha(HomePalette.Accent, 110)
        canvas.drawArc(rect, 35f, 58f, false, arcPaint)
        arcPaint.color = HomePalette.Accent
    }

    private fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)
}