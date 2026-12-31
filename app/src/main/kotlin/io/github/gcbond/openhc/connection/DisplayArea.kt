package io.github.gcbond.openhc.connection

import android.annotation.SuppressLint
import android.content.Context
import io.github.gcbond.openhc.settings.AppSettings

/**
 * 投屏画面区域：优先用实测的投屏视图大小，其次用 Activity 窗口大小，最后用整块屏幕；「全屏显示」关时后两者
 * 还要让出底部导航栏（比如车机装了常驻悬浮底栏，全屏时会被它挡住）。声明给手机的屏幕尺寸必须和画面区域一致，
 * 手机才按它编码、不拉伸。分屏或窗口尺寸变化后，实测值和窗口值都会重新记录。
 */
internal object DisplayArea {
    /**
     * 这次连接开始时用的全屏设置。投屏页按它藏栏，保证画面区域和这次声明给手机的尺寸一致：
     * 连接中途改设置不影响本次（手机中途不理会尺寸变化）。
     */
    @Volatile
    var activeFullScreen: Boolean = true

    /** 实测的底部导航栏高度（像素，不管它此刻显不显示）；0 表示还没测到。由界面拿到窗口插入量时记下。 */
    @Volatile
    var measuredNavigationBarHeight: Int = 0

    /** 投屏视图是不是正显示着：显示时 Activity 的 decor 内容区只是投屏页，量窗口大小要避开它。 */
    @Volatile
    var projectionVisible: Boolean = false

    /** 本次连接声明给手机的画布宽、高，只用于日志对照投屏视图的实际大小。 */
    @Volatile
    var declaredWidth: Int = 0

    @Volatile
    var declaredHeight: Int = 0

    /** 声明用的屏幕参数：按实测投屏区域 → Activity 窗口 → 整屏，再按全屏设置处理导航栏。 */
    fun screenFor(context: Context, fullScreen: Boolean): ScreenSpec {
        val screen = DeviceInfo.screen(context)
        val settings = AppSettings(context)
        val window = WindowArea.parse(settings.windowArea)
        val measured = ProjectionArea.parse(settings.projectionArea)
        return DisplayPlan.usableScreen(screen, fullScreen, navigationBarHeight(context), window, measured)
    }

    /** 记下当前 Activity 窗口的实际像素；整屏对不上或比整屏大时忽略。 */
    fun onWindowArea(context: Context, width: Int, height: Int) {
        val screen = DeviceInfo.screen(context)
        val area = WindowArea(width, height, screen.width, screen.height)
        if (!area.isUsableFor(screen)) return
        val settings = AppSettings(context)
        val encoded = area.encode()
        if (settings.windowArea == encoded) return
        settings.windowArea = encoded
    }

    /** 记下投屏视图实测的像素；量错了（比整屏大等）时忽略。 */
    fun onProjectionArea(context: Context, width: Int, height: Int, fullScreen: Boolean) {
        if (width <= 0 || height <= 0) return
        val screen = DeviceInfo.screen(context)
        val area = ProjectionArea(
            width = width,
            height = height,
            fullScreen = fullScreen,
            screenWidth = screen.width,
            screenHeight = screen.height,
            window = WindowArea.parse(AppSettings(context).windowArea),
        )
        if (!area.isUsableFor(screen, fullScreen)) return
        val settings = AppSettings(context)
        val encoded = area.encode()
        if (settings.projectionArea == encoded) return
        settings.projectionArea = encoded
    }

    /** 底部导航栏高度：优先用实测值，没有就用系统资源里的默认高度，再没有就是 0。 */
    @SuppressLint("DiscouragedApi", "InternalInsetResource")
    fun navigationBarHeight(context: Context): Int {
        measuredNavigationBarHeight.takeIf { it > 0 }?.let { return it }
        val id = context.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id != 0) context.resources.getDimensionPixelSize(id) else 0
    }
}