package io.github.gcbond.openhc.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.BluetoothChannel
import io.github.gcbond.openhc.connection.ConnectDevice
import io.github.gcbond.openhc.connection.ConnectDeviceList
import io.github.gcbond.openhc.settings.AutoConnectMode
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.relay.RelayDiscovery
import io.github.gcbond.openhc.wireless.AutoHold
import io.github.gcbond.openhc.wireless.PhoneLabel
import io.github.gcbond.openhc.wireless.WirelessNotice
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 首页「连接手机」卡片上的无线操作。 */
internal class WirelessActions(
    val onStart: () -> Unit,
    val onStop: () -> Unit,
    val onShowProjection: () -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenAppSettings: () -> Unit,
    /** 去系统里的「修改系统设置」页（安卓 6～7 用旧接口开热点时）。 */
    val onOpenWriteSettings: () -> Unit = {},
    val onEnableBluetooth: () -> Unit,
    val onResetTrustStore: () -> Unit,
    /** 扫码卡片右上角的快捷切换：在「车机开热点」和「5 GHz 直连」之间换（改设置并重画）。 */
    val onSwitchWirelessMode: (Boolean) -> Unit = {},
    /**
     * 「快速回连」：不弹选手机，直接拨上次连成功的那台（和设置页「让车机连这台手机」同一套动作）。
     * 还没连成功过手机时由调用方提示一句，这里不做判断。
     */
    val onQuickConnect: () -> Unit = {},
    /** 首页设备列表：点了哪台手机，就让车机主动回连哪台（不用重新扫码）。 */
    val onConnectDevice: (String) -> Unit = {},
)

/** 二维码外面补的白边占边长的比例（约 2 个模块）。 */
private const val QR_EXTRA_QUIET = 0.04f

/**
 * 首页：顶栏左边「设置」、正中深浅色切换、右边应用标记和名称；下面一张「连接手机」卡片，页脚是当前模式和版本。
 * 缺身份参数时卡片上面一条提示。
 *
 * 卡片不分有线、无线：空闲时写两种连法（点「开始连接」扫码、插数据线），按钮是「开始连接」（走无线扫码）；
 * 插线由 MainActivity 直接开始有线（插线优先）。开着「只用数据线连接」时不扫码、没有按钮，插上就连。
 * 有线在进行时卡片显示有线的状态，无线在进行时显示无线的（等扫码时是二维码）。窄屏整页滚动。
 *
 * android4-support 分支：main 的 Compose 版本照搬成普通 View 树，每次状态变化重画整页。
 * 本分支没有 WiFi Direct（5 GHz 直连）的后端，扫码卡片右上角不放「热点 / 直连」切换。
 */
internal class HomeView(context: Context) : ScrollView(context) {

    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    /** 左卡上的实时时间和日期；切走页面后停止刷新。 */
    private var clockText: TextView? = null
    private var dateText: TextView? = null
    private var lastDate: String? = null
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockFormat = SimpleDateFormat("HH:mm:ss", Locale.CHINA)
    private val dateFormat = SimpleDateFormat("M月d日 EEEE", Locale.CHINA)
    private val clockTick = object : Runnable {
        override fun run() {
            updateClock()
            clockHandler.postDelayed(this, delayToNextSecond())
        }
    }

    /** 普通首页的常驻骨架：状态变化时只替换中栏/提示条等局部，不再整页 removeAllViews 重建。 */
    private var normalPage: NormalPage? = null

    private class NormalPage(
        val widthPx: Int,
        val heightPx: Int,
        val tight: Boolean,
        val threeColumn: Boolean,
        val dark: Boolean,
        var identityKey: String,
        val identityHost: LinearLayout,
        val bannerHost: LinearLayout,
        val row: LinearLayout?,
        val stack: LinearLayout?,
        val footerHost: LinearLayout,
        var left: View,
        var center: View,
        var right: View,
        var footer: View,
        var bannerKey: String,
        var snapshot: HomeSnapshot,
        var wiredOnly: Boolean,
        var autoConnectMode: AutoConnectMode,
        val gap: Int,
        val contentWidth: Int,
        var fitPosted: Boolean = false,
    )

    init {
        setBackgroundColor(Palette.Background)
        isFillViewport = true
        addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (clockText != null) startClock()
    }

    override fun onDetachedFromWindow() {
        clockHandler.removeCallbacks(clockTick)
        super.onDetachedFromWindow()
    }

    private fun startClock() {
        clockHandler.removeCallbacks(clockTick)
        updateClock()
        clockHandler.postDelayed(clockTick, delayToNextSecond())
    }

    /** 对齐到下一整秒，避免每次回调的耗时累积成钟表越走越偏、反复在错位时刻触发排版。 */
    private fun delayToNextSecond(): Long = 1000L - (System.currentTimeMillis() % 1000L)

    private fun updateClock() {
        val now = Date()
        clockText?.text = clockFormat.format(now)
        // 日期一天只变一次：每秒都 setText 会让老车机白白多走一次 TextView 重排。
        val date = dateFormat.format(now)
        if (date != lastDate) {
            lastDate = date
            dateText?.text = date
        }
    }

    fun render(
        wireless: WirelessUiState,
        identity: IdentityLoader.Result,
        wirelessActions: WirelessActions,
        onShowProjection: () -> Unit,
        onOpenSettings: () -> Unit,
        onToggleTheme: (Boolean) -> Unit = {},
    ) {
        val prefs = WirelessPreferences(context)
        val identityLoaded = identity is IdentityLoader.Result.Loaded
        // 设置是在设置页里改的，回到首页时重新读，拿到的都是新值。
        val wiredOnly = prefs.wiredOnly
        val carHotspot = prefs.carHotspot
        val wifiDirect = prefs.usesWifiDirect
        val autoConnectMode = prefs.autoConnectMode
        val devices = ConnectDeviceList.load(context)
        val snapshot = collectHomeSnapshot(context, identityLoaded, prefs, devices)

        val dm = resources.displayMetrics
        val widthDp = dm.widthPixels / dm.density
        val heightDp = dm.heightPixels / dm.density
        compactPage = heightDp < Dimens.CompactHeight
        val tight = heightDp < 620f
        val sideDp = if (widthDp >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val side = context.dp(sideDp)
        // 宽屏三栏：左「本机状态」、中「连接」、右「连接前自检」。窄屏竖着叠，整页滚动。
        val threeColumn = widthDp >= DASHBOARD_MIN_WIDTH_DP
        val gap = context.dp(if (tight) 12f else 16f)
        val cardPad = context.dp(if (tight) 16f else 22f)
        val contentWidth = dm.widthPixels - side * 2
        val centerWidth = if (threeColumn) ((contentWidth - gap * 2) * 1.4f / 3.4f).toInt() else contentWidth
        val centerInner = (centerWidth - cardPad * 2).coerceAtLeast(context.dp(160f))
        val cardMinHeight = if (threeColumn) {
            (dm.heightPixels - context.dp(if (tight) 128f else 156f)).coerceAtLeast(context.dp(300f))
        } else {
            0
        }

        val identityKey = identityKeyOf(identity)
        val dark = Palette.dark
        val old = normalPage
        if (old != null &&
            old.widthPx == dm.widthPixels &&
            old.heightPx == dm.heightPixels &&
            old.tight == tight &&
            old.threeColumn == threeColumn &&
            old.dark == dark
        ) {
            // 状态变化只替换受影响的局部，保留三栏、左右卡和页脚，避免整页重建。
            if (identityKey != old.identityKey) updateIdentity(old, identity, identityKey)
            val newBannerKey = bannerKeyOf(wireless)
            if (newBannerKey != old.bannerKey) updateBanner(old, wireless, wirelessActions, newBannerKey)
            val snapshotChanged = old.snapshot != snapshot
            val prefsChanged = old.wiredOnly != wiredOnly || old.autoConnectMode != autoConnectMode
            val parent = old.row ?: old.stack!!
            if (snapshotChanged || prefsChanged) {
                val newLeft = stateCard(snapshot, prefs, tight, cardMinHeight)
                replaceChild(
                    parent, 0, newLeft,
                    if (old.threeColumn) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                old.left = newLeft
            }
            if (snapshotChanged) {
                val newRight = checkCard(snapshot, tight, cardMinHeight)
                replaceChild(
                    parent, 2, newRight,
                    if (old.threeColumn) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                    else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = context.dp(12f)
                    },
                )
                old.right = newRight
            }
            if (prefsChanged) {
                val newFooter = footer(prefs)
                old.footerHost.removeAllViews()
                old.footerHost.addView(newFooter, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
                old.footer = newFooter
            }
            val newCenter = dashboardConnectCard(
                wireless = wireless,
                identityLoaded = identityLoaded,
                wiredOnly = wiredOnly,
                carHotspot = carHotspot,
                wifiDirect = wifiDirect,
                wirelessActions = wirelessActions,
                onShowProjection = onShowProjection,
                lastPhone = prefs.lastPhone,
                quickConnect = prefs.quickConnect,
                devices = devices,
                centerInnerPx = centerInner,
                tight = tight,
                minHeightPx = cardMinHeight,
            )
            replaceChild(
                parent, 1, newCenter,
                if (old.threeColumn) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.4f).apply {
                    leftMargin = gap
                    rightMargin = gap
                } else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(12f)
                },
            )
            old.center = newCenter
            old.snapshot = snapshot
            old.wiredOnly = wiredOnly
            old.autoConnectMode = autoConnectMode
            fitPageRow(old)
            startClock()
            return
        }

        clockText = null
        dateText = null
        root.removeAllViews()
        setBackgroundDrawable(context.homePageBackground())
        root.setPadding(side, 0, side, 0)
        root.layoutParams = (root.layoutParams ?: ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )).apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }

        root.addView(
            topBar(
                context,
                start = listOf(context.homeSettingsButton(onOpenSettings)),
                end = emptyList(),
                onToggleTheme = onToggleTheme,
            ),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (tight) 8f else 16f)
            },
        )
        val identityHost = context.column()
        root.addView(identityHost, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        identityNotice(identity)?.let {
            identityHost.addView(it)
            identityHost.visibility = View.VISIBLE
        } ?: run { identityHost.visibility = View.GONE }

        val bannerHost = context.column()
        root.addView(bannerHost, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = context.dp(if (tight) 8f else 14f)
        })
        homeBanners(wireless, wirelessActions)?.let {
            bannerHost.addView(it, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            bannerHost.visibility = View.VISIBLE
        } ?: run { bannerHost.visibility = View.GONE }

        val left = stateCard(snapshot, prefs, tight, cardMinHeight)
        val center = dashboardConnectCard(
            wireless = wireless,
            identityLoaded = identityLoaded,
            wiredOnly = wiredOnly,
            carHotspot = carHotspot,
            wifiDirect = wifiDirect,
            wirelessActions = wirelessActions,
            onShowProjection = onShowProjection,
            lastPhone = prefs.lastPhone,
            quickConnect = prefs.quickConnect,
            devices = devices,
            centerInnerPx = centerInner,
            tight = tight,
            minHeightPx = cardMinHeight,
        )
        val right = checkCard(snapshot, tight, cardMinHeight)

        var row: LinearLayout? = null
        var stack: LinearLayout? = null
        if (threeColumn) {
            val three = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setBaselineAligned(false)
                addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                addView(center, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.4f).apply {
                    leftMargin = gap
                    rightMargin = gap
                })
                addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            }
            root.addView(three, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (tight) 10f else 18f)
            })
            row = three
        } else {
            val stackView = context.column()
            stackView.addView(left, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            stackView.addView(center, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(12f)
            })
            stackView.addView(right, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(12f)
            })
            root.addView(stackView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (tight) 10f else 18f)
            })
            stack = stackView
        }
        val footerHost = context.column()
        root.addView(footerHost, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = context.dp(if (tight) 6f else 10f)
            bottomMargin = context.dp(if (tight) 8f else 14f)
        })
        val footer = footer(prefs)
        footerHost.addView(footer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        val page = NormalPage(
            widthPx = dm.widthPixels,
            heightPx = dm.heightPixels,
            tight = tight,
            threeColumn = threeColumn,
            dark = dark,
            identityKey = identityKey,
            identityHost = identityHost,
            bannerHost = bannerHost,
            row = row,
            stack = stack,
            footerHost = footerHost,
            left = left,
            center = center,
            right = right,
            footer = footer,
            bannerKey = bannerKeyOf(wireless),
            snapshot = snapshot,
            wiredOnly = wiredOnly,
            autoConnectMode = autoConnectMode,
            gap = gap,
            contentWidth = contentWidth,
        )
        normalPage = page
        fitPageRow(page)
        startClock()
    }

    /** 状态变化时只替换中栏和需要更新的局部，保留三栏、左右卡和页脚。 */
    private fun updateIdentity(page: NormalPage, identity: IdentityLoader.Result, key: String) {
        page.identityKey = key
        page.identityHost.removeAllViews()
        val view = identityNotice(identity)
        if (view != null) {
            page.identityHost.addView(view)
            page.identityHost.visibility = View.VISIBLE
        } else {
            page.identityHost.visibility = View.GONE
        }
    }

    private fun updateBanner(
        page: NormalPage,
        wireless: WirelessUiState,
        actions: WirelessActions,
        key: String,
    ) {
        page.bannerKey = key
        page.bannerHost.removeAllViews()
        val banner = homeBanners(wireless, actions)
        if (banner != null) {
            page.bannerHost.addView(banner, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            page.bannerHost.visibility = View.VISIBLE
        } else {
            page.bannerHost.visibility = View.GONE
        }
    }

    private fun replaceChild(parent: ViewGroup, index: Int, child: View, lp: LinearLayout.LayoutParams) {
        parent.removeViewAt(index)
        parent.addView(child, index, lp)
    }

    /**
     * 同步算好三栏行高度，不再等 root.post 做第二次布局。
     * 顶栏、提示条、底栏高度直接量出来，这样状态更新时卡片底边和页脚不会先按自然高度排一遍再被拉回。
     */
    private fun fitPageRow(page: NormalPage) {
        val row = page.row ?: return
        val viewport = height
        if (viewport <= 0) {
            if (page.fitPosted) return
            page.fitPosted = true
            root.post {
                page.fitPosted = false
                if (normalPage === page) fitPageRow(page)
            }
            return
        }
        val contentWidth = (root.width - root.paddingLeft - root.paddingRight).let {
            if (it > 0) it else page.contentWidth
        }
        var used = root.paddingTop + root.paddingBottom
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child.visibility == View.GONE) continue
            val lp = child.layoutParams as? LinearLayout.LayoutParams
            val leftMargin = lp?.leftMargin ?: 0
            val rightMargin = lp?.rightMargin ?: 0
            val topMargin = lp?.topMargin ?: 0
            val bottomMargin = lp?.bottomMargin ?: 0
            if (child === row) {
                used += topMargin + bottomMargin
                continue
            }
            val childWidth = (contentWidth - leftMargin - rightMargin).coerceAtLeast(0)
            child.measure(
                View.MeasureSpec.makeMeasureSpec(childWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            used += child.measuredHeight + topMargin + bottomMargin
        }
        val fitted = (viewport - used).coerceAtLeast(context.dp(300f))
        val lp = row.layoutParams
        if (lp.height != fitted) {
            lp.height = fitted
            row.layoutParams = lp
        }
    }

    private fun identityKeyOf(identity: IdentityLoader.Result): String = when (identity) {
        is IdentityLoader.Result.Loaded -> "loaded"
        IdentityLoader.Result.Missing -> "missing"
        is IdentityLoader.Result.Invalid -> "invalid:${identity.reason}"
    }

    private fun bannerKeyOf(wireless: WirelessUiState): String {
        if (wireless.phase != WirelessPhase.IDLE) return ""
        val notice = wireless.notice?.takeUnless { it == WirelessNotice.WiredOnly }
            ?.let { wirelessNoticeText(context, it) }.orEmpty()
        val hold = wireless.autoHold?.takeIf { it.needsAction() && it != AutoHold.IDENTITY_MISSING }
        return "$notice|${hold?.name.orEmpty()}"
    }

    /** 左栏「本机状态」：时间、系统/蓝牙/WiFi/上次连接 + 底部自动连接模式。 */
    private fun stateCard(
        snapshot: HomeSnapshot,
        prefs: WirelessPreferences,
        tight: Boolean,
        minHeightPx: Int,
    ): View {
        val inner = context.column()
        val chipText = when {
            prefs.wiredOnly -> "仅数据线"
            BluetoothChannel.isExternal(context) -> "外置蓝牙"
            else -> "无线连接"
        }
        inner.addView(
            context.homeCardHeader(
                "本机状态",
                context.homeBadge(
                    chipText,
                    HomePalette.Accent,
                    HomePalette.BlueChipBg,
                    HomePalette.BlueChipBorder,
                    sizeSp = if (tight) 10f else 11f,
                ),
                tight,
            ),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        val clock = context.textView("", sizeSp = if (tight) 36f else 44f, color = HomePalette.Text, bold = true).apply {
            includeFontPadding = false
            setPadding(0, context.dp(if (tight) 8f else 12f), 0, 0)
            maxLines = 1
        }
        val date = context.textView("", sizeSp = if (tight) 12f else 13f, color = HomePalette.Muted).apply {
            setPadding(0, context.dp(4f), 0, 0)
            maxLines = 1
            text = dateFormat.format(Date())
        }
        clockText = clock
        dateText = date
        lastDate = date.text.toString()
        inner.addView(clock, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        inner.addView(date, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        inner.addView(
            context.homeDivider(),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(1f).coerceAtLeast(1)).apply {
                topMargin = context.dp(if (tight) 8f else 10f)
                bottomMargin = context.dp(if (tight) 4f else 6f)
            },
        )
        inner.addView(context.homeInfoRow(Glyphs.Monitor, "系统版本", snapshot.systemVersion, HomePalette.TextSoft, tight))
        inner.addView(
            context.homeInfoRow(
                Glyphs.Bluetooth, "蓝牙", snapshot.bluetoothText,
                if (snapshot.bluetoothOk) HomePalette.Positive else HomePalette.Warn, tight,
            ),
        )
        inner.addView(
            context.homeInfoRow(
                Glyphs.Bluetooth, "蓝牙地址", snapshot.bluetoothAddress ?: "未读取",
                if (snapshot.bluetoothAddress != null) HomePalette.TextSoft else HomePalette.Warn, tight,
            ),
        )
        inner.addView(
            context.homeInfoRow(
                Glyphs.Wifi, "WiFi", snapshot.wifiText,
                if (snapshot.wifiText == "未开启") HomePalette.Warn else HomePalette.Positive, tight,
            ),
        )
        inner.addView(
            context.homeInfoRow(
                Glyphs.Phone, "上次连接", snapshot.lastPhoneLabel ?: "暂无记录",
                if (snapshot.lastPhoneLabel != null) HomePalette.TextSoft else HomePalette.Muted, tight,
            ),
        )
        // 卡片比内容高时把底部自动连接块推到底边（和参考图一致）。
        inner.addView(View(context), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val modeBox = context.column().apply {
            background = context.roundedBackground(HomePalette.Panel, 12f, HomePalette.PanelBorder, 1f)
            setPadding(context.dp(12f), context.dp(9f), context.dp(12f), context.dp(9f))
        }
        modeBox.addView(
            context.textView("自动连接", sizeSp = if (tight) 10f else 11f, color = HomePalette.Muted).apply { maxLines = 1 },
        )
        modeBox.addView(
            context.textView(
                if (prefs.wiredOnly) "仅数据线" else autoConnectSummary(prefs.autoConnectMode),
                sizeSp = if (tight) 13f else 14f,
                color = if (prefs.wiredOnly) HomePalette.Muted else HomePalette.Positive,
                bold = true,
            ).apply {
                setPadding(0, context.dp(3f), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        modeBox.addView(
            context.textView(snapshot.channelText, sizeSp = if (tight) 10f else 11f, color = HomePalette.Muted).apply {
                setPadding(0, context.dp(3f), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        inner.addView(
            modeBox,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (tight) 8f else 12f)
            },
        )
        return context.homeCard(inner, minHeightPx, tight = tight)
    }

    /** 右栏「连接前自检」：5 项状态 + 通过数。 */
    private fun checkCard(snapshot: HomeSnapshot, tight: Boolean, minHeightPx: Int): View {
        val inner = context.column()
        val badge = context.homeBadge(
            if (snapshot.allOk) "全部正常" else "需处理 ${snapshot.total - snapshot.passed} 项",
            if (snapshot.allOk) HomePalette.Positive else HomePalette.Warn,
            if (snapshot.allOk) HomePalette.PositiveBg else HomePalette.WarnBg,
            if (snapshot.allOk) HomePalette.PositiveBorder else HomePalette.WarnBorder,
            sizeSp = if (tight) 10f else 11f,
        )
        inner.addView(
            context.homeCardHeader("连接前自检", badge, tight),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        val scoreRow = context.row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(if (tight) 10f else 14f), 0, context.dp(if (tight) 8f else 10f))
        }
        scoreRow.addView(context.homeScoreBadge(snapshot.passed, snapshot.total, snapshot.allOk, tight))
        val summary = context.column().apply {
            setPadding(context.dp(12f), 0, 0, 0)
        }
        summary.addView(
            context.textView(
                if (snapshot.allOk) "状态良好" else "还有 ${snapshot.total - snapshot.passed} 项要处理",
                sizeSp = if (tight) 15f else 17f,
                color = if (snapshot.allOk) HomePalette.Positive else HomePalette.Warn,
                bold = true,
            ).apply { maxLines = 1 },
        )
        summary.addView(
            context.textView(
                if (snapshot.allOk) "连接前检查已全部通过" else "有问题的项目已在下面标出",
                sizeSp = if (tight) 10f else 11f,
                color = HomePalette.Muted,
            ).apply {
                setPadding(0, context.dp(4f), 0, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        scoreRow.addView(summary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inner.addView(scoreRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        inner.addView(
            context.homeDivider(),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, context.dp(1f).coerceAtLeast(1)).apply {
                bottomMargin = context.dp(if (tight) 3f else 5f)
            },
        )
        for (item in snapshot.checks) {
            val color = if (item.ok) HomePalette.Positive else HomePalette.Warn
            inner.addView(
                context.homeInfoRow(
                    glyph = null,
                    label = item.label,
                    value = item.value,
                    valueColor = color,
                    tight = tight,
                    dotColor = color,
                    valueBold = item.ok,
                ),
            )
        }
        inner.addView(View(context), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        inner.addView(
            context.textView(
                "每次连接前自动检查，有问题在这里标出",
                sizeSp = if (tight) 10f else 11f,
                color = HomePalette.Muted,
            ).apply {
                setPadding(0, context.dp(if (tight) 8f else 12f), 0, 0)
                maxLines = 2
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        return context.homeCard(inner, minHeightPx, tight = tight)
    }

    /** 中栏「连接」：空闲时显示待连接光环、扫码说明、回连/开始按钮、已配对手机列表和连接方式切换。 */
    private fun dashboardConnectCard(
        wireless: WirelessUiState,
        identityLoaded: Boolean,
        wiredOnly: Boolean,
        carHotspot: Boolean,
        wifiDirect: Boolean,
        wirelessActions: WirelessActions,
        onShowProjection: () -> Unit,
        lastPhone: String?,
        quickConnect: Boolean,
        devices: List<ConnectDevice>,
        centerInnerPx: Int,
        tight: Boolean,
        minHeightPx: Int,
    ): View {
        val inner = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        when {
            wireless.phase != WirelessPhase.IDLE -> {
                val qr = wireless.qrCode.takeIf { wireless.phase == WirelessPhase.WAITING_FOR_SCAN }
                if (qr != null) {
                    wirelessScanContent(inner, wireless, qr, wirelessActions, availableWidthPx = centerInnerPx)
                } else {
                    inner.addView(statusHead(Glyphs.Wifi, wirelessPhaseTitle(context, wireless), HomePalette.Text))
                    inner.addView(spacerV(if (tight) 12f else 18f))
                    centered { wirelessStatusBody(inner, wireless, availableWidthPx = centerInnerPx) }
                    inner.addView(spacerV(if (tight) 12f else 18f))
                    inner.addView(buttonRow(wirelessActiveButtons(wireless, wirelessActions)))
                }
            }
            else -> {
                // 中栏空闲内容整体上移 30dp（原 50dp → 20dp），给卡片下部留出显示已配对设备的位置。
                inner.addView(spacerV(20f))
                inner.addView(context.homeStatusRing("待连接", if (tight) 104 else 132))
                inner.addView(spacerV(if (tight) 8f else 12f))
                val title = when {
                    wiredOnly -> "插线连接"
                    wifiDirect -> "扫码连接"
                    else -> "扫码连接"
                }
                inner.addView(
                    context.textView(title, sizeSp = if (tight) 20f else 22f, color = HomePalette.Text, bold = true).apply {
                        gravity = Gravity.CENTER
                        maxLines = 1
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                inner.addView(
                    context.textView(
                        if (wiredOnly) context.getString(R.string.home_connect_wired_only_note) else context.getString(R.string.home_scan_text),
                        sizeSp = if (tight) 12f else 13f,
                        color = HomePalette.Muted,
                    ).apply {
                        gravity = Gravity.CENTER
                        setPadding(0, context.dp(4f), 0, 0)
                        maxLines = 2
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                inner.addView(spacerV(if (tight) 10f else 14f))
                centered {
                    inner.addView(
                        buttonRow(
                            idleButtons(
                                wireless, identityLoaded, wiredOnly, wirelessActions, lastPhone, quickConnect,
                                availableWidthPx = centerInnerPx,
                            ),
                        ),
                    )
                }
                inner.addView(spacerV(if (tight) 8f else 12f))
                val showSwitch = !wiredOnly && !carHotspot
                val method = when {
                    wiredOnly -> "连接方式：数据线"
                    carHotspot -> "连接方式：车机自带热点"
                    wifiDirect -> "连接方式：5 GHz 直连"
                    else -> "连接方式：车机开热点"
                }
                inner.addView(
                    context.homeModeChip(
                        method,
                        if (showSwitch) {
                            { wirelessActions.onSwitchWirelessMode(!wifiDirect) }
                        } else {
                            null
                        },
                        warn = false,
                        tight = tight,
                    ),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                val hint = when {
                    wiredOnly -> null
                    carHotspot -> "热点名称与密码在设置里填写"
                    showSwitch && !wifiDirect -> "鸿蒙 2.0 手机请切换为 5 GHz 直连"
                    showSwitch && wifiDirect -> "鸿蒙 NEXT / 4.x 手机两种方式都能用"
                    else -> null
                }
                if (hint != null) {
                    inner.addView(
                        context.textView(
                            hint,
                            sizeSp = if (tight) 12f else 13.2f,
                            color = if (showSwitch && !wifiDirect) HomePalette.Warn else HomePalette.Muted,
                        ).apply {
                            gravity = Gravity.CENTER
                            setPadding(0, context.dp(6f), 0, 0)
                            maxLines = 1
                        },
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                    )
                }
                // 卡片底部留出的空间：最近连过 / 已配对的手机，点一行直接回连。
                if (devices.isNotEmpty()) {
                    inner.addView(spacerV(if (tight) 5f else 8f))
                    addDashboardDeviceList(inner, devices, wirelessActions.onConnectDevice, tight)
                }
            }
        }
        return context.homeCard(inner, minHeightPx, centerVertically = true, tight = tight)
    }

    private fun autoConnectSummary(mode: AutoConnectMode): String = when (mode) {
        AutoConnectMode.CLIENT -> "客户端 · 车机主动连手机"
        AutoConnectMode.BEACON -> "BLE 广播 · 等待手机回连"
        AutoConnectMode.AUTO -> "自动 · 按车机能力选择"
        AutoConnectMode.OFF -> "已关闭"
    }

    /** 缺连接参数时的提示卡片：醒目的提醒色底，正常时不显示。 */
    private fun identityNotice(identity: IdentityLoader.Result): View? {
        val text = when (identity) {
            IdentityLoader.Result.Missing -> context.getString(R.string.home_identity_missing)
            is IdentityLoader.Result.Invalid -> context.getString(R.string.home_identity_invalid, identity.reason)
            is IdentityLoader.Result.Loaded -> return null
        }
        val inner = context.column()
        inner.addView(
            context.textView(context.getString(R.string.home_identity_title), sizeSp = UiType.status, color = Palette.Warn, bold = true),
        )
        inner.addView(
            context.textView(text, sizeSp = UiType.hint, color = Palette.Text).apply {
                setPadding(0, context.dp(4f), 0, 0)
            },
        )
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.roundedBackground(Palette.WarnBackground, 14f, Palette.WarnBorder)
            setPadding(context.dp(16f), context.dp(10f), context.dp(16f), context.dp(10f))
            addView(inner)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (compactPage) 12f else 20f)
            }
        }
    }

    /**
     * 空闲时要车主注意的事，放在卡片上方的琥珀色提示条里：上次连接为什么结束、为什么开始不了、自动连接缺什么
     * （缺的能直接去处理时带一个按钮）。连接进行中这些写在卡片里。
     */
    private fun homeBanners(
        wireless: WirelessUiState,
        actions: WirelessActions,
    ): View? {
        if (wireless.phase != WirelessPhase.IDLE) return null
        val wirelessNotice = wireless.notice?.takeUnless { it == WirelessNotice.WiredOnly }
            ?.let { wirelessNoticeText(context, it) }
        // 缺身份参数由上面的身份提示卡片说，不重复。
        val hold = wireless.autoHold?.takeIf { it.needsAction() && it != AutoHold.IDENTITY_MISSING }
        val holdText = hold?.let { wirelessAutoHoldText(context, it) }
        if (wirelessNotice == null && holdText == null) return null
        val column = context.column()
        fun banner(text: String, action: String? = null, onAction: (() -> Unit)? = null) {
            column.addView(warnBanner(text, action, onAction), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { if (column.childCount > 0) topMargin = context.dp(8f) })
        }
        wirelessNotice?.let { banner(it) }
        if (hold != null && holdText != null) {
            val action: Pair<String?, (() -> Unit)?> = when (hold) {
                AutoHold.OVERLAY_MISSING, AutoHold.UI_NOT_SHOWN, AutoHold.BLUETOOTH_ADDRESS_MISSING ->
                    context.getString(R.string.home_banner_open_settings) to actions.onOpenSettings
                // 外置蓝牙模式下系统蓝牙的状态不参与判断，这条 hold 走到这儿是别的原因，
                // 给「打开蓝牙」按钮会把车主引去开一个用不上的开关。
                AutoHold.BLUETOOTH_OFF ->
                    if (BluetoothChannel.isExternal(context)) null to null
                    else context.getString(R.string.wireless_action_enable_bt) to actions.onEnableBluetooth
                AutoHold.PERMISSIONS_MISSING -> context.getString(R.string.wireless_action_grant) to actions.onStart
                else -> null to null
            }
            banner(holdText, action.first, action.second)
        }
        return column
    }

    /** 琥珀色细框的一条：左边提醒图标，右边可以带一个按钮。 */
    private fun warnBanner(text: String, action: String?, onAction: (() -> Unit)?): LinearLayout {
        val row = context.row().apply {
            background = context.roundedBackground(Palette.WarnBackground, 14f, Palette.WarnBorder)
            setPadding(context.dp(16f), context.dp(if (compactPage) 8f else 10f), context.dp(16f), context.dp(if (compactPage) 8f else 10f))
        }
        row.addView(
            IconView(context, Glyphs.Alert, Palette.Warn, context.dp(20f)),
            LinearLayout.LayoutParams(context.dp(20f), context.dp(20f)).apply { rightMargin = context.dp(12f) },
        )
        row.addView(
            context.textView(text, sizeSp = if (compactPage) 14f else 15f, color = Palette.Text),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (action != null && onAction != null) {
            row.addView(
                context.textView(action, sizeSp = UiType.action(compactPage), color = Palette.Warn).apply {
                    gravity = Gravity.CENTER
                    background = context.roundedBackground(0x00000000, 12f, Palette.Warn)
                    setPadding(context.dp(16f), context.dp(9f), context.dp(16f), context.dp(9f))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onAction() }
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = context.dp(12f)
                },
            )
        }
        return row
    }

    /**
     * 首页的卡片：有线在进行就显示有线的状态，无线在进行就显示无线的（等扫码时是二维码），都没有就是两种连法和「开始连接」。
     * 除了等扫码，都是居中排：大图标、状态、一两句说明、按钮。
     */
    private fun connectCard(
        wireless: WirelessUiState,
        identityLoaded: Boolean,
        wiredOnly: Boolean,
        carHotspot: Boolean,
        wifiDirect: Boolean,
        wirelessActions: WirelessActions,
        onShowProjection: () -> Unit,
        fill: Boolean,
        /** 上次连成功的那台手机的蓝牙地址（「快速回连」拨它）。还没连成功过是 null。 */
        lastPhone: String?,
        /** 设置里开着「首页显示『快速回连』」。 */
        quickConnect: Boolean,
        /** 已连接过 / 已配对的手机列表：车主点哪台就主动连哪台，不用重新扫码。 */
        devices: List<ConnectDevice> = emptyList(),
    ): View {
        val inner = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        when {
            wireless.phase != WirelessPhase.IDLE -> {
                val qr = wireless.qrCode.takeIf { wireless.phase == WirelessPhase.WAITING_FOR_SCAN }
                if (qr != null) {
                    wirelessScanContent(inner, wireless, qr, wirelessActions)
                } else {
                    inner.addView(statusHead(Glyphs.Wifi, wirelessPhaseTitle(context, wireless), Palette.Text))
                    inner.addView(spacerV(if (compactPage) 14f else 24f))
                    centered { wirelessStatusBody(inner, wireless) }
                    inner.addView(spacerV(if (compactPage) 14f else 24f))
                    inner.addView(buttonRow(wirelessActiveButtons(wireless, wirelessActions)))
                }
            }
            else -> {
                // 空闲：「开始连接」紧跟在两种连法下面，说明放最后（按钮要显眼）。
                inner.addView(ways(wiredOnly, carHotspot, wifiDirect, wirelessActions))
                inner.addView(spacerV(if (compactPage) 14f else 24f))
                centered {
                    inner.addView(buttonRow(idleButtons(wireless, identityLoaded, wiredOnly, wirelessActions, lastPhone, quickConnect)))
                    inner.addView(spacerV(if (compactPage) 10f else 14f))
                }
                if (devices.isNotEmpty()) {
                    addDeviceList(inner, devices, wirelessActions.onConnectDevice)
                    inner.addView(spacerV(if (compactPage) 10f else 14f))
                }
                centered { idleLines(inner, wireless, wiredOnly, carHotspot, wifiDirect, lastPhone, quickConnect) }
            }
        }
        return cardBox(context, inner, centerVertically = fill)
    }

    /**
     * 三栏首页中栏底部的精简设备列表：单行样式、最多列最近 2 台，刚好放进卡片下部留出的空间。
     * 更多设备仍可在设置页「车机主动连接」里选。
     */
    private fun addDashboardDeviceList(
        inner: LinearLayout,
        devices: List<ConnectDevice>,
        onConnectDevice: (String) -> Unit,
        tight: Boolean,
    ) {
        val limit = MAX_DASHBOARD_DEVICES
        val shown = devices.take(limit)
        val title = if (devices.size > limit) {
            "已配对手机（共 ${devices.size} 台）· 点击直接连接"
        } else {
            "已配对手机 · 点击直接连接"
        }
        inner.addView(
            context.textView(title, sizeSp = if (tight) 10.8f else 12f, color = HomePalette.Muted).apply {
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, context.dp(3f))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        for (d in shown) {
            val row = context.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                background = context.roundedBackground(HomePalette.Panel, 10f, HomePalette.PanelBorder, 1f)
                setPadding(context.dp(10f), context.dp(4f), context.dp(10f), context.dp(4f))
                isClickable = true
                isFocusable = true
                setOnClickListener { onConnectDevice(d.address) }
            }
            row.addView(
                context.textView(d.label, sizeSp = if (tight) 19.8f else 21.6f, color = HomePalette.Text, bold = d.lastUsed).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            val tag = when {
                d.lastUsed -> context.getString(R.string.home_device_last_used)
                d.paired -> context.getString(R.string.home_device_paired)
                else -> context.getString(R.string.home_device_known)
            }
            row.addView(
                context.textView(tag, sizeSp = if (tight) 16.2f else 18f, color = HomePalette.Muted).apply {
                    maxLines = 1
                    setPadding(context.dp(6f), 0, 0, 0)
                },
            )
            row.addView(
                context.textView(context.getString(R.string.home_device_connect), sizeSp = if (tight) 18f else 19.8f, color = HomePalette.Accent, bold = true).apply {
                    maxLines = 1
                    setPadding(context.dp(10f), 0, 0, 0)
                },
            )
            inner.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (tight) 3f else 4f)
            })
        }
    }

    /**
     * 首页「已配对手机」列表：多台手机切换时不用每次重新扫码，点哪台就让车机主动回连哪台。
     * 只显示前 [MAX_HOME_DEVICES] 台，其余在设置页「车机主动连接」里选。
     */
    private fun addDeviceList(inner: LinearLayout, devices: List<ConnectDevice>, onConnectDevice: (String) -> Unit) {
        val shown = devices.take(MAX_HOME_DEVICES)
        inner.addView(
            context.textView("已配对手机 · 点击直接连接", sizeSp = UiType.hint, color = HomePalette.Muted).apply {
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, context.dp(4f))
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        for (d in shown) {
            val row = context.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                background = context.roundedBackground(HomePalette.Panel, 11f, HomePalette.PanelBorder, 1f)
                setPadding(context.dp(12f), context.dp(7f), context.dp(12f), context.dp(7f))
                isClickable = true
                isFocusable = true
                setOnClickListener { onConnectDevice(d.address) }
            }
            val labels = context.column()
            labels.addView(
                context.textView(d.label, sizeSp = UiType.status, color = HomePalette.Text, bold = d.lastUsed).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
            )
            val tag = when {
                d.lastUsed -> context.getString(R.string.home_device_last_used)
                d.paired -> context.getString(R.string.home_device_paired)
                else -> context.getString(R.string.home_device_known)
            }
            labels.addView(
                context.textView(tag, sizeSp = UiType.hint, color = HomePalette.Muted).apply {
                    setPadding(0, context.dp(2f), 0, 0)
                    maxLines = 1
                },
            )
            row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(
                context.textView(context.getString(R.string.home_device_connect), sizeSp = UiType.hint, color = HomePalette.Accent, bold = true).apply {
                    setPadding(context.dp(10f), 0, 0, 0)
                },
            )
            inner.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(5f)
            })
        }
        if (devices.size > shown.size) {
            inner.addView(
                context.textView(
                    context.getString(R.string.home_devices_more, devices.size - shown.size),
                    sizeSp = UiType.hint, color = HomePalette.Muted,
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, context.dp(6f), 0, 0)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
    }

    /** 把后面往卡片里加的内容整体按居中排（状态页居中，宽屏等扫码时右栏靠左）。 */
    private fun centered(block: () -> Unit) {
        centeredText = true
        try {
            block()
        } finally {
            centeredText = false
        }
    }

    /** 状态页的文字是否居中。 */
    private var centeredText = false

    /** 进行中的状态：大图标，下面状态（「等待插线」「正在连接」「投屏中」……）。 */
    private fun statusHead(glyph: String, title: String, titleColor: Int): LinearLayout {
        val column = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        column.addView(iconTile(context, glyph, large = true))
        column.addView(
            context.textView(title, sizeSp = UiType.cardTitle(compactPage), color = titleColor, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, context.dp(if (compactPage) 10f else 16f), 0, 0)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        return column
    }

    /**
     * 空闲：两种连法并排（窄屏上下排；开着「只用数据线连接」时只有插线）。
     * 扫码那张卡片右上角有个切换图标，点一下在「车机开热点」和「5 GHz 直连」之间换，只换标题；
     * 卡片里的说明两种模式共用一条，切换后卡片高度不会变，模式相关的提示放在卡片下方。
     * 「车机自带热点」是车主自己配的，不给一键切换顶掉。
     */
    private fun ways(wiredOnly: Boolean, carHotspot: Boolean, wifiDirect: Boolean, actions: WirelessActions): View {
        val wide = resources.displayMetrics.widthPixels / resources.displayMetrics.density - 2 * Dimens.PageSide >= WAY_TILE_MIN
        val showSwitch = !wiredOnly && !carHotspot
        fun scanTile(): View = wayTile(
            Glyphs.Wifi,
            context.getString(if (wifiDirect) R.string.home_scan_title_direct else R.string.home_scan_title_hotspot),
            context.getString(R.string.home_scan_text),
            switch = if (showSwitch) {
                { actions.onSwitchWirelessMode(!wifiDirect) }
            } else {
                null
            },
        )
        // 只走外置蓝牙无线：只保留无线扫码卡片，去掉插数据线连法卡片。
        return scanTile().apply {
            layoutParams = LinearLayout.LayoutParams(context.dp(WAY_TILE_MAX), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    /**
     * 一种连法：上面大图标，下面名称和一句话，居中。[switch] 不为空时摆在卡片右上角
     * （扫码那张卡片用它切换热点 / 直连），点它不触发卡片本身的其他行为。
     */
    private fun wayTile(glyph: String, title: String, text: String, switch: (() -> Unit)? = null): View {
        val padV = if (compactPage) 16 else 24
        val tile = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = context.roundedBackground(Palette.SegmentBackground, 18f)
            setPadding(context.dp(20f), context.dp(padV.toFloat()), context.dp(20f), context.dp(padV.toFloat()))
            addView(iconTile(context, glyph, large = true))
            addView(
                context.textView(title, sizeSp = UiType.rowTitle(compactPage) * 1.15f, color = Palette.Text, bold = true).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, context.dp(if (compactPage) 10f else 14f), 0, 0)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            addView(
                context.textView(text, sizeSp = UiType.rowSummary(compactPage), color = Palette.Muted).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, context.dp(4f), 0, 0)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        if (switch == null) return tile
        // 右上角一个圈起来的互换图标，压在卡片上。
        val side = if (compactPage) 40 else 44
        val button = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = context.roundedBackground(Palette.Tint, side / 2f)
            addView(IconView(context, Glyphs.Swap, Palette.Accent, context.dp(side * 0.5f)))
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(
                if (title == context.getString(R.string.home_scan_title_direct)) {
                    R.string.home_scan_switch_to_hotspot
                } else {
                    R.string.home_scan_switch_to_direct
                },
            )
            setOnClickListener { switch() }
        }
        return android.widget.FrameLayout(context).apply {
            addView(tile, android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            addView(button, android.widget.FrameLayout.LayoutParams(context.dp(side.toFloat()), context.dp(side.toFloat()), Gravity.TOP or Gravity.END).apply {
                val m = if (compactPage) 8 else 10
                setMargins(0, context.dp(m.toFloat()), context.dp(m.toFloat()), 0)
            })
        }
    }

    /**
     * 空闲时的小字：车机蓝牙和无线方式，自动连接的情况（只是说明的那些）。要处理的事在上方提示条里。
     * 扫码卡片有切换（热点 / 直连）时，在这里补一句这个模式适合谁：热点模式下用琥珀色提醒鸿蒙 2.0 的手机只能用直连。
     */
    private fun idleLines(
        inner: LinearLayout,
        wireless: WirelessUiState,
        wiredOnly: Boolean,
        carHotspot: Boolean,
        wifiDirect: Boolean,
        lastPhone: String?,
        quickConnect: Boolean,
    ) {
        if (wiredOnly) {
            inner.addView(line(context.getString(R.string.home_connect_wired_only_note), Palette.Muted))
        } else {
            // 外置蓝牙模式：链路走 USB 接收器，车机自己的系统蓝牙开不开都不相干。
            // 这时候说「车机要打开蓝牙」会把车主引到系统设置里去开一个用不上的开关。
            val tagline = if (BluetoothChannel.isExternal(context)) {
                context.getString(R.string.wireless_tagline_external)
            } else {
                context.getString(R.string.wireless_tagline)
            }
            inner.addView(line(tagline + " " + wirelessNetworkText(context, wireless, wifiDirect), Palette.Muted))
            // 「快速回连」只在设置里开了才显示，说明也只在这时写：拨的是哪台，连成功过一次以后才写得出名字。
            if (quickConnect) {
                inner.addView(
                    line(
                        if (lastPhone != null) {
                            context.getString(R.string.home_quick_connect_note, PhoneLabel.of(context, lastPhone))
                        } else {
                            context.getString(R.string.home_quick_connect_none)
                        },
                        Palette.Muted,
                    ),
                )
            }
            if (!carHotspot) {
                inner.addView(
                    line(
                        context.getString(if (wifiDirect) R.string.home_scan_direct_note else R.string.home_scan_hotspot_note),
                        if (wifiDirect) Palette.Muted else Palette.Warn,
                    ),
                )
            }
            wireless.autoHold?.takeUnless { it.needsAction() }?.let { wirelessAutoHoldText(context, it) }
                ?.let { inner.addView(line(it, Palette.Muted)) }
        }
    }

    /** 等扫码：状态、二维码、连接码、说明、「停止」。[availableWidthPx] 是卡片内部可用宽（三栏首页用）。 */
    private fun wirelessScanContent(
        inner: LinearLayout,
        state: WirelessUiState,
        qr: String,
        actions: WirelessActions,
        availableWidthPx: Int? = null,
    ) {
        inner.addView(
            context.textView(
                wirelessPhaseTitle(context, state),
                sizeSp = UiType.cardTitle(compactPage),
                color = HomePalette.Text,
                bold = true,
            ).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val qrHolder = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, context.dp(8f), 0, context.dp(8f))
        }
        // 二维码按卡片宽度算，宽屏首页三栏时限制在 196dp 内、并留出按钮和说明的高度。
        val available = if (availableWidthPx != null) {
            availableWidthPx.coerceAtLeast(context.dp(QrPinLayout.MIN_QR))
        } else {
            val widthPx = resources.displayMetrics.widthPixels
            val sidePx = context.dp(if (widthPx / resources.displayMetrics.density >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow)
            val cardPad = context.dp((if (compactPage) Dimens.CardPaddingCompact else Dimens.CardPadding).toFloat())
            (widthPx - sidePx * 2 - cardPad * 2).coerceAtLeast(context.dp(QrPinLayout.MIN_QR))
        }
        val maxQr = if (availableWidthPx != null) {
            minOf(context.dp(QrPinLayout.MAX_QR), context.dp(196f))
        } else {
            context.dp(QrPinLayout.MAX_QR)
        }
        val qrPx = minOf(available, maxQr).coerceAtLeast(context.dp(QrPinLayout.FLOOR_QR))
        qrHolder.addView(ImageView(context).apply {
            setImageBitmap(QrCodes.bitmap(qr, qrPx))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.WHITE)
            // 老车机屏幕小，不做平滑，模块边缘保持锐利。
            (drawable as? android.graphics.drawable.BitmapDrawable)?.paint?.isFilterBitmap = false
        }, LinearLayout.LayoutParams(qrPx, qrPx))

        state.pinCode?.let { pin ->
            val widthDp = qrPx / resources.displayMetrics.density
            val (box, gap) = QrPinLayout.pinRow(
                widthDp,
                pin.length,
                if (compactPage) QrPinLayout.PIN_BOX_COMPACT else QrPinLayout.PIN_BOX,
            )
            if (box > 0f) {
                qrHolder.addView(spacerV(if (compactPage) 10f else 16f))
                qrHolder.addView(pinBoxes(context, pin, box, gap))
            }
        }
        inner.addView(qrHolder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        centered {
            inner.addView(bodyText(wirelessHint(context, state), Palette.Text2))
            inner.addView(line(context.getString(R.string.home_connect_or_cable), Palette.Muted))
            if (state.addressMismatch) inner.addView(line(context.getString(R.string.wireless_warning_manual_address), Palette.Warn))
            state.notice?.let { inner.addView(line(wirelessNoticeText(context, it), Palette.Warn)) }
            inner.addView(line(wirelessNetworkText(context, state), Palette.Muted))
            state.beacon?.let { wirelessBeaconText(context, it) }?.let { inner.addView(line(it, Palette.Muted)) }
            inner.addView(spacerV(if (compactPage) 10f else 16f))
            inner.addView(buttonRow(listOf(stopButton(state, actions))))
        }
    }

    /** 无线连接中（没有二维码时）的正文：现在在做什么，连接码，要注意的事。[availableWidthPx] 是卡片内部可用宽。 */
    private fun wirelessStatusBody(inner: LinearLayout, state: WirelessUiState, availableWidthPx: Int = 0) {
        inner.addView(bodyText(wirelessHint(context, state), Palette.Text2))
        inner.addView(line(wirelessNetworkText(context, state), Palette.Muted))
        state.pinCode?.let { pin ->
            val widthPx = if (availableWidthPx > 0) availableWidthPx else resources.displayMetrics.widthPixels - context.dp(64f)
            val widthDp = widthPx / resources.displayMetrics.density
            val (box, gap) = QrPinLayout.pinRow(
                widthDp,
                pin.length,
                if (compactPage) QrPinLayout.PIN_BOX_COMPACT else QrPinLayout.PIN_BOX,
            )
            if (box > 0f) {
                inner.addView(pinBoxes(context, pin, box, gap), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(14f) })
            }
        }
        if (state.addressMismatch) inner.addView(line(context.getString(R.string.wireless_warning_manual_address), Palette.Warn))
        state.notice?.let { inner.addView(line(wirelessNoticeText(context, it), Palette.Warn)) }
        state.beacon?.let { wirelessBeaconText(context, it) }?.let { inner.addView(line(it, Palette.Muted)) }
    }

    private fun stopButton(state: WirelessUiState, actions: WirelessActions): View =
        pillButton(context, context.getString(R.string.action_stop), primary = false, enabled = state.phase != WirelessPhase.STOPPING, onClick = actions.onStop)

    private fun wirelessActiveButtons(state: WirelessUiState, actions: WirelessActions): List<View> {
        val buttons = mutableListOf<View>()
        if (state.phase == WirelessPhase.PROJECTING) {
            buttons += pillButton(context, context.getString(R.string.action_show_projection), onClick = actions.onShowProjection)
        }
        buttons += stopButton(state, actions)
        return buttons
    }

    /** 空闲时的按钮：只走无线「快速回连」+「开始连接」。 */
    private fun idleButtons(
        wireless: WirelessUiState,
        identityLoaded: Boolean,
        wiredOnly: Boolean,
        wirelessActions: WirelessActions,
        lastPhone: String?,
        quickConnect: Boolean,
        availableWidthPx: Int? = null,
    ): List<View> = wirelessIdleButtons(wireless, identityLoaded, wirelessActions, lastPhone, quickConnect, availableWidthPx)

    private fun wirelessIdleButtons(
        state: WirelessUiState,
        identityLoaded: Boolean,
        actions: WirelessActions,
        lastPhone: String?,
        quickConnect: Boolean,
        availableWidthPx: Int? = null,
    ): List<View> {
        val start = context.getString(R.string.home_connect_start)
        // 「快速回连」：直接拨上次连成功的那台，不弹选手机。还没有连成功过的手机时按钮也在，点了一行提示怎么先连一次。
        val quick = pillButton(
            context,
            context.getString(R.string.home_quick_connect),
            primary = false,
            onClick = actions.onQuickConnect,
        )
        return when (val notice = state.notice) {
            is WirelessNotice.PermissionsDenied -> if (notice.permanently) {
                listOf(
                    pillButton(context, context.getString(R.string.wireless_action_app_settings), onClick = actions.onOpenAppSettings),
                    pillButton(context, start, primary = false, onClick = actions.onStart),
                )
            } else {
                listOf(pillButton(context, context.getString(R.string.wireless_action_grant), onClick = actions.onStart))
            }
            // 「修改系统设置」只能去系统设置页打开：给它自己的按钮，别让车主以为只能干看着。
            WirelessNotice.WriteSettingsRequired -> listOf(
                pillButton(context, context.getString(R.string.wireless_action_app_settings), onClick = actions.onOpenWriteSettings),
                pillButton(context, start, primary = false, onClick = actions.onStart),
            )
            WirelessNotice.BluetoothOff -> if (BluetoothChannel.isExternal(context)) {
                // 外置蓝牙模式下不该出现「系统蓝牙关着」：链路走 USB 接收器，系统蓝牙开不开都不相干。
                listOf(pillButton(context, start, primary = false, onClick = actions.onStart))
            } else {
                listOf(
                    pillButton(context, context.getString(R.string.wireless_action_enable_bt), onClick = actions.onEnableBluetooth),
                    pillButton(context, start, primary = false, onClick = actions.onStart),
                )
            }
            WirelessNotice.BluetoothAddressMissing -> if (BluetoothChannel.isExternal(context)) {
                // 外置模式下地址由 dongle 提供，dongle 没就绪时会自动重来，不该叫车主去手填地址。
                listOf(pillButton(context, start, primary = false, onClick = actions.onStart))
            } else {
                listOf(pillButton(context, context.getString(R.string.wireless_action_fill_bt), onClick = actions.onOpenSettings))
            }
            is WirelessNotice.TrustStoreCorrupt ->
                listOf(pillButton(context, context.getString(R.string.action_reset_trust), onClick = actions.onResetTrustStore))
            // 正常空闲：设置里开了「首页显示『快速回连』」才在左边放它（拨上次那台），右边「开始连接」扫码。
            // 没开时「开始连接」独占一行。
            else -> if (quickConnect) {
                // 两个按钮并排、各占一半：都用 pillButton 的 minWidth 会叠起来超过卡片宽，窄屏上文字被挤成竖排。
                listOf(
                    quickStartRow(
                        quick,
                        pillButton(context, start, enabled = identityLoaded, onClick = actions.onStart),
                        availableWidthPx = availableWidthPx,
                    ),
                )
            } else {
                listOf(pillButton(context, start, enabled = identityLoaded, onClick = actions.onStart))
            }
        }
    }

    /**
     * 「快速回连」和「开始连接」跟上面两种连法对齐：
     * 宽屏时两张卡片并排，这排按钮就按同样的总宽、同样的间距各占一半，左右边线和中间缝隙都压在卡片上；
     * 窄屏时卡片是上下两张满宽，按钮也上下排、各自满宽。
     */
    private fun quickStartRow(quick: View, start: View, availableWidthPx: Int? = null): View {
        // pillButton 自带 minWidth（180/320dp），两个并排会超过卡片宽：把 minWidth 清掉，宽度由这里定死。
        listOf(quick, start).forEach { (it as? TextView)?.minimumWidth = 0 }
        if (availableWidthPx != null) {
            val gap = context.dp(10f)
            if (availableWidthPx < context.dp(220f)) {
                return LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    addView(quick, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    addView(start, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = context.dp(10f)
                    })
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                }
            }
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(quick, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(start, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = gap })
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
        val widthPx = resources.displayMetrics.widthPixels
        val sideDp = if (widthPx / resources.displayMetrics.density >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val wide = widthPx / resources.displayMetrics.density - 2 * sideDp >= WAY_TILE_MIN
        if (!wide) {
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(quick, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(start, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(12f)
                })
                // 告诉 buttonRow 这一块要占满卡片宽（否则按钮会缩成自己的最小宽，跟上面两张卡片对不齐）。
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
        // 和 ways() 里并排两张卡片用同一个式子算总宽，才能严丝合缝对上。
        val total = minOf(
            context.dp(WAY_TILE_MAX * 2 + TILE_GAP_DP),
            widthPx - 2 * context.dp(sideDp),
        )
        val gap = context.dp(TILE_GAP_DP)
        val each = (total - gap) / 2
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(quick, LinearLayout.LayoutParams(each, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(start, LinearLayout.LayoutParams(each, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = gap })
        }
    }

    /** 页脚：左边当前模式，右边版本。 */
    private fun footer(prefs: WirelessPreferences): View {
        val row = context.row().apply {
            gravity = Gravity.BOTTOM
        }
        row.addView(
            context.textView(
                context.getString(R.string.home_mode, modeSummary(context, prefs)),
                sizeSp = UiType.footer(compactPage),
                color = HomePalette.Muted,
            ),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        row.addView(
            context.textView(
                context.getString(R.string.home_version, BuildConfig.VERSION_NAME),
                sizeSp = UiType.footer(compactPage),
                color = HomePalette.Muted,
            ),
        )
        return row
    }

    /** 中转模式首页：本机连 HiCar 但不本地显示，扫描并勾选一台接收设备后转发画面/声音。 */
    fun renderRelay(
        wireless: WirelessUiState,
        identity: IdentityLoader.Result,
        wirelessActions: WirelessActions,
        onShowProjection: () -> Unit,
        onOpenSettings: () -> Unit,
        onToggleTheme: (Boolean) -> Unit = {},
        receivers: List<RelayDiscovery.ReceiverInfo>,
        devices: List<ConnectDevice> = emptyList(),
        scanning: Boolean,
        selectedIp: String?,
        onScan: () -> Unit,
        onSelect: (RelayDiscovery.ReceiverInfo) -> Unit,
    ) {
        val prefs = WirelessPreferences(context)
        val identityLoaded = identity is IdentityLoader.Result.Loaded
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val heightDp = resources.displayMetrics.heightPixels / resources.displayMetrics.density
        compactPage = heightDp < Dimens.CompactHeight
        val compact = compactPage
        val sideDp = if (widthDp >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val side = context.dp(sideDp)
        val wide = widthDp - sideDp * 2 >= WAY_TILE_MIN
        val fill = wide || heightDp >= widthDp
        normalPage = null
        clockText = null
        dateText = null
        root.removeAllViews()
        setBackgroundColor(Palette.Background)
        root.setPadding(side, 0, side, 0)
        root.layoutParams = (root.layoutParams as? ViewGroup.LayoutParams)?.apply {
            height = if (fill) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        } ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        root.addView(
            topBar(
                context,
                start = listOf(
                    topBarButton(context, context.getString(R.string.action_settings), glyph = Glyphs.Gear, onClick = onOpenSettings),
                ),
                end = emptyList(),
                onToggleTheme = onToggleTheme,
            ),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (compact) 10f else 18f)
            },
        )
        identityNotice(identity)?.let { root.addView(it) }
        val card = when {
            // 中转模式投屏中：本机不显示画面（画面已转发到接收端），只给「中转中 + 停止」，不提供「回到投屏画面」。
            wireless.phase == WirelessPhase.PROJECTING -> relayProjectingCard(selectedIp, wirelessActions.onStop, fill)
            // 扫码/连接中：沿用无线卡片（二维码/进度/停止）——手机扫的是本机二维码。
            wireless.phase != WirelessPhase.IDLE -> connectCard(
                wireless, identityLoaded, false, prefs.carHotspot, prefs.usesWifiDirect,
                wirelessActions, onShowProjection, fill, prefs.lastPhone, quickConnect = false,
            )
            else -> relayConnectCard(wireless, wirelessActions, receivers, devices, scanning, selectedIp, onScan, onSelect, fill)
        }
        root.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (fill) 0 else ViewGroup.LayoutParams.WRAP_CONTENT,
                if (fill) 1f else 0f,
            ).apply {
                topMargin = context.dp(if (compact) 12f else 20f)
                bottomMargin = context.dp(if (compact) 8f else 12f)
            },
        )
        root.addView(
            footer(prefs),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(if (compact) 8f else 14f)
            },
        )
    }

    /** 中转模式投屏中卡片：本机不显示画面，只显示「中转中」状态和停止，避免中转端误显示投屏画面。 */
    private fun relayProjectingCard(selectedIp: String?, onStop: () -> Unit, fill: Boolean): View {
        val inner = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        inner.addView(statusHead(Glyphs.Wifi, "中转中", Palette.Text))
        inner.addView(spacerV(if (compactPage) 10f else 14f))
        val target = if (selectedIp.isNullOrEmpty()) "接收端" else "接收端（$selectedIp）"
        inner.addView(line("画面与声音已转发到$target，本机不显示画面。", Palette.Muted))
        inner.addView(spacerV(if (compactPage) 14f else 20f))
        inner.addView(buttonRow(listOf(pillButton(context, "停止", primary = false, enabled = true, onClick = onStop))))
        return cardBox(context, inner, centerVertically = fill)
    }

    /** 中转模式空闲卡片：扫描 + 接收端列表（点击勾选）+ 开始连接（需先勾选）。 */
    private fun relayConnectCard(
        wireless: WirelessUiState,
        wirelessActions: WirelessActions,
        receivers: List<RelayDiscovery.ReceiverInfo>,
        devices: List<ConnectDevice>,
        scanning: Boolean,
        selectedIp: String?,
        onScan: () -> Unit,
        onSelect: (RelayDiscovery.ReceiverInfo) -> Unit,
        fill: Boolean,
    ): View {
        val inner = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        inner.addView(statusHead(Glyphs.Wifi, "中转模式", Palette.Text))
        inner.addView(spacerV(if (compactPage) 10f else 14f))
        inner.addView(line("扫描并勾选一台接收设备，再点「开始连接」；手机会自动连到本机。", Palette.Muted))

        val scanRow = context.row()
        val tip = when {
            scanning -> "扫描中…"
            receivers.isEmpty() -> "未发现接收设备，点右侧扫描"
            else -> "发现 ${receivers.size} 台接收设备"
        }
        scanRow.addView(
            line(tip, if (receivers.isEmpty() && !scanning) Palette.Warn else Palette.Muted),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        scanRow.addView(pillButton(context, if (scanning) "扫描中" else "扫描", primary = false, enabled = !scanning, onClick = onScan))
        inner.addView(scanRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8f)
        })

        for (r in receivers) {
            val sel = r.ip == selectedIp
            val row = context.row().apply {
                background = context.roundedBackground(
                    if (sel) Palette.WarnBackground else Palette.Background, 12f, if (sel) Palette.Warn else Palette.Muted,
                )
                setPadding(context.dp(12f), context.dp(8f), context.dp(12f), context.dp(8f))
                isClickable = true
                isFocusable = true
                setOnClickListener { onSelect(r) }
            }
            row.addView(
                context.textView("${r.name}  ${r.ip}", sizeSp = UiType.status, color = Palette.Text, bold = sel),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            row.addView(context.textView("${r.width}x${r.height} @${r.fps}", sizeSp = UiType.hint, color = Palette.Muted))
            inner.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(6f)
            })
        }

        inner.addView(spacerV(if (compactPage) 10f else 14f))
        if (devices.isNotEmpty()) {
            if (selectedIp == null) {
                inner.addView(
                    context.textView(
                        context.getString(R.string.relay_devices_need_receiver),
                        sizeSp = UiType.hint, color = Palette.Muted,
                    ).apply { gravity = Gravity.START },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            } else {
                addDeviceList(inner, devices, wirelessActions.onConnectDevice)
            }
            inner.addView(spacerV(if (compactPage) 10f else 14f))
        }
        inner.addView(
            buttonRow(
                listOf(
                    pillButton(context, "开始连接", primary = true, enabled = selectedIp != null, wide = true, onClick = wirelessActions.onStart),
                ),
            ),
        )
        if (selectedIp == null) {
            inner.addView(spacerV(6f))
            inner.addView(line("请先扫描并勾选接收设备", Palette.Warn))
        }
        return cardBox(context, inner, centerVertically = fill)
    }

    /** 接收模式首页：镜像中转端的无线入口——显示中转二维码，并可触发中转端的「无线连接 / 快速连接」。 */
    fun renderReceiver(
        wireless: WirelessUiState,
        qr: String?,
        phaseOrdinal: Int,
        relayConnected: Boolean,
        mirrorTitle: String?,
        mirrorDetail: String?,
        mirrorNotice: String?,
        canControl: Boolean,
        onWireless: () -> Unit,
        onQuick: () -> Unit,
        onStop: () -> Unit,
        onOpenSettings: () -> Unit,
        onToggleTheme: (Boolean) -> Unit = {},
    ) {
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        val heightDp = resources.displayMetrics.heightPixels / resources.displayMetrics.density
        compactPage = heightDp < Dimens.CompactHeight
        val compact = compactPage
        val sideDp = if (widthDp >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val side = context.dp(sideDp)
        normalPage = null
        clockText = null
        dateText = null
        root.removeAllViews()
        setBackgroundColor(Palette.Background)
        root.setPadding(side, 0, side, 0)
        root.layoutParams = (root.layoutParams as? ViewGroup.LayoutParams)?.apply {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        } ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        root.addView(
            topBar(
                context,
                start = listOf(
                    topBarButton(context, context.getString(R.string.action_settings), glyph = Glyphs.Gear, onClick = onOpenSettings),
                ),
                end = emptyList(),
                onToggleTheme = onToggleTheme,
            ),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(if (compact) 10f else 18f)
            },
        )
        val inner = context.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val shownTitle = if (phaseOrdinal > 0) (mirrorTitle ?: "接收模式") else "接收模式"
        inner.addView(statusHead(Glyphs.Wifi, shownTitle, Palette.Text))
        centered {
            inner.addView(spacerV(if (compactPage) 10f else 14f))
            inner.addView(
                line(
                    if (relayConnected) "当前连接中转端：已连接" else "当前连接中转端：未连接",
                    if (relayConnected) Palette.Text2 else Palette.Warn,
                ),
            )
            if (qr != null) {
                inner.addView(spacerV(8f))
                val sidePx = context.dp(sideDp)
                val available = (resources.displayMetrics.widthPixels - sidePx * 2 - context.dp(48f))
                    .coerceAtLeast(context.dp(QrPinLayout.MIN_QR))
                val qrPx = minOf(available, context.dp(QrPinLayout.MAX_QR)).coerceAtLeast(context.dp(QrPinLayout.FLOOR_QR))
                inner.addView(
                    ImageView(context).apply {
                        setImageBitmap(QrCodes.bitmap(qr, qrPx))
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    },
                )
            }
            mirrorDetail?.takeIf { it.isNotBlank() }?.let { inner.addView(line(it, Palette.Text2)) }
            mirrorNotice?.takeIf { it.isNotBlank() }?.let { inner.addView(line(it, Palette.Warn)) }
            inner.addView(spacerV(if (compactPage) 12f else 16f))
            if (phaseOrdinal > 0) {
                // 连接中：隐藏「快速连接 / 无线连接」，避免重复点击；只留停止。
                inner.addView(buttonRow(listOf(pillButton(context, "停止", primary = false, enabled = true, onClick = onStop))))
            } else if (canControl) {
                inner.addView(
                    buttonRow(
                        listOf(
                            pillButton(context, "快速连接", primary = true, onClick = onQuick),
                            pillButton(context, "无线连接", primary = false, onClick = onWireless),
                        ),
                    ),
                )
            } else {
                inner.addView(line("在设置里填中转设备 IP 且与其同网段，这里就能镜像中转端的连接入口", Palette.Muted))
            }
        }
        root.addView(
            cardBox(context, inner, centerVertically = true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = context.dp(if (compact) 12f else 20f)
                bottomMargin = context.dp(if (compact) 8f else 12f)
            },
        )
        root.addView(
            footer(WirelessPreferences(context)),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(if (compact) 8f else 14f)
            },
        )
    }

    // ---------- 小工具 ----------

    private fun spacerV(heightDp: Float): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, context.dp(heightDp))
    }

    /** 一排按钮，居中，按钮之间 12dp。按钮自己要满宽时（窄屏上竖着排的两个按钮）尊重它自己的宽度。 */
    private fun buttonRow(buttons: List<View>): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            buttons.forEachIndexed { index, view ->
                val wantFill = (view.layoutParams as? LinearLayout.LayoutParams)?.width == ViewGroup.LayoutParams.MATCH_PARENT
                addView(
                    view,
                    LinearLayout.LayoutParams(
                        if (wantFill) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { if (index > 0) leftMargin = context.dp(12f) },
                )
            }
        }

    /** 卡片里的一两句正文。 */
    private fun bodyText(text: String, color: Int): View =
        context.textView(text, sizeSp = UiType.cardText(compactPage), color = color).apply {
            gravity = if (centeredText) Gravity.CENTER else Gravity.START
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    /** 卡片里的一行小字（说明、提醒）。 */
    private fun line(text: String, color: Int): View =
        context.textView(text, sizeSp = UiType.hint, color = color).apply {
            gravity = if (centeredText) Gravity.CENTER else Gravity.START
            setPadding(0, context.dp(8f), 0, 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    private companion object {
        /** 两种连法并排要的最小内容宽（dp）。 */
        const val WAY_TILE_MIN = 520f

        /** 首页三栏布局的最小屏宽（dp）；低于它时三张卡片上下叠。 */
        const val DASHBOARD_MIN_WIDTH_DP = 860f

        /** 只有一种连法时的最大宽（dp）。 */
        const val WAY_TILE_MAX = 380f

        /** 两种连法并排时两张卡片之间的间距（dp）。首页那排按钮用同一个数，才对得上卡片。 */
        const val TILE_GAP_DP = 20f

        /** 首页设备列表最多直接显示几台（其余去设置页「车机主动连接」里选）。 */
        const val MAX_HOME_DEVICES = 5

        /** 三栏首页中栏底部区域较矮，只直接列最近 2 台，其余在设置页选。 */
        const val MAX_DASHBOARD_DEVICES = 2
    }
}

/** 当前模式一句话：无线方式，后面接自动连接手机的模式。首页页脚和设置页底部共用。 */
internal fun modeSummary(context: Context, prefs: WirelessPreferences): String {
    if (prefs.wiredOnly) return context.getString(R.string.home_mode_wired_only)
    val parts = mutableListOf(context.getString(R.string.home_mode_both))
    when (prefs.autoConnectMode) {
        AutoConnectMode.CLIENT -> parts += context.getString(R.string.home_mode_auto_client)
        AutoConnectMode.BEACON -> parts += context.getString(R.string.home_mode_auto_beacon)
        AutoConnectMode.AUTO -> parts += context.getString(R.string.home_mode_auto_auto)
        AutoConnectMode.OFF -> Unit
    }
    return parts.joinToString(" · ")
}
