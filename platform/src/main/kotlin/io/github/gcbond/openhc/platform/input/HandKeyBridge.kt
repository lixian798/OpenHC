package io.github.gcbond.openhc.platform.input

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import io.github.gcbond.openhc.platform.compat.DiagLog
import io.github.gcbond.openhc.platform.media.MediaKeyForwarder
import java.lang.reflect.Method

/**
 * 奇瑞 T1A 私有方向盘键通道桥接。
 *
 * 车机不把方向盘键派成标准 [android.view.KeyEvent]，也不发标准广播；底层是注册在 ServiceManager 的
 * Binder 服务 `handkey_service`（AIDL：`IHandKeyInput` / `IHandKeyListener`）。系统应用
 * `com.chery.media` 自带的客户端封装（`com.oem.frameworks.input.HandKeyManager`）打包在它自己的
 * dex 里、不在 bootclasspath，普通应用引用不到，这里照原 AIDL 协议用反射 + 手写 Parcel/Binder 直接对接。
 *
 * 协议（反编译 com.chery.media 得到）：
 * - 服务描述符 `com.oem.frameworks.input.IHandKeyInput`
 *   transact 1 = register(IHandKeyListener)，2 = unregister(IHandKeyListener)
 * - 回调描述符 `com.oem.frameworks.input.IHandKeyListener`
 *   transact 1 = onHandKeyEvent(int state, int keyCode)，Parcel 先读 state 再读 keyCode
 *
 * 回调发生在 Binder 线程池，调用方需自行切回主线程。
 */
class HandKeyBridge(
    private val onEvent: (state: Int, privateCode: Int) -> Unit,
) {
    private var remote: IBinder? = null
    private var listener: IBinder? = null

    @Volatile
    private var started = false

    /** 取系统 Binder 服务并注册按键监听；取不到或注册失败只记日志、不抛异常。 */
    fun start() {
        if (started) return
        val binder = try {
            getHandKeyService()
        } catch (e: Throwable) {
            DiagLog.w(TAG, "反射取 handkey_service 失败：${e.message}", e)
            null
        }
        if (binder == null) {
            DiagLog.w(TAG, "handkey_service 未取到：私有方向盘键不可用（标准媒体键仍照常）")
            return
        }

        val stub: IBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == TRANSACTION_ON_EVENT) {
                    try {
                        data.enforceInterface(DESC_LISTENER)
                        val state = data.readInt()
                        val privateCode = data.readInt()
                        DiagLog.i(TAG, "私有方向盘键：state=$state code=$privateCode")
                        onEvent(state, privateCode)
                    } catch (e: Throwable) {
                        DiagLog.w(TAG, "解析私有键回调失败：${e.message}", e)
                    }
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }

        var data: Parcel? = null
        var reply: Parcel? = null
        try {
            data = Parcel.obtain()
            reply = Parcel.obtain()
            data.writeInterfaceToken(DESC_INPUT)
            data.writeStrongBinder(stub)
            binder.transact(TRANSACTION_REGISTER, data, reply, 0)
            reply.readException()
            remote = binder
            listener = stub
            started = true
            DiagLog.i(TAG, "已注册 handkey_service 私有按键监听")
        } catch (e: Throwable) {
            DiagLog.w(TAG, "注册私有按键监听失败：${e.message}", e)
        } finally {
            data?.recycle()
            reply?.recycle()
        }
    }

    /** 注销监听；可重复调用。 */
    fun stop() {
        if (!started) return
        val binder = remote
        val stub = listener
        remote = null
        listener = null
        started = false
        if (binder == null) return

        var data: Parcel? = null
        var reply: Parcel? = null
        try {
            data = Parcel.obtain()
            reply = Parcel.obtain()
            data.writeInterfaceToken(DESC_INPUT)
            data.writeStrongBinder(stub)
            binder.transact(TRANSACTION_UNREGISTER, data, reply, 0)
            reply.readException()
            DiagLog.i(TAG, "已注销 handkey_service 私有按键监听")
        } catch (e: Throwable) {
            DiagLog.w(TAG, "注销私有按键监听失败：${e.message}", e)
        } finally {
            data?.recycle()
            reply?.recycle()
        }
    }

    /** 反射 `ServiceManager.getService(String)`（4.4 隐藏 API，普通应用可反射调用）。 */
    private fun getHandKeyService(): IBinder? {
        val manager = Class.forName("android.os.ServiceManager")
        val getService: Method = manager.getMethod("getService", String::class.java)
        return getService.invoke(null, SERVICE_NAME) as? IBinder
    }

    companion object {
        private const val TAG = "OpenHC-Keys"

        const val SERVICE_NAME = "handkey_service"
        const val DESC_INPUT = "com.oem.frameworks.input.IHandKeyInput"
        const val DESC_LISTENER = "com.oem.frameworks.input.IHandKeyListener"

        const val TRANSACTION_REGISTER = 1
        const val TRANSACTION_UNREGISTER = 2
        const val TRANSACTION_ON_EVENT = 1

        /**
         * 车机私有键码 → 安卓媒体键码；null 表示不处理（音量、通话、菜单、语音等功能键交还车机）。
         *
         * 键码表（反编译 com.oem.frameworks.input.KeyCode）：
         * 35 WHEEL_KEY_SEEK_ADD 下一首；36 WHEEL_KEY_SEEK_SUB 上一首；32 WHEEL_KEY_MODE 模式/播放暂停；
         * 33/34 音量加减；37/38 接听/挂断；39 语音；40 车联；41 导航；42 菜单；43 设置；49 静音。
         */
        fun toAndroidKey(privateCode: Int): Int? = when (privateCode) {
            35 -> MediaKeyForwarder.KEYCODE_MEDIA_NEXT
            36 -> MediaKeyForwarder.KEYCODE_MEDIA_PREVIOUS
            32 -> MediaKeyForwarder.KEYCODE_MEDIA_PLAY_PAUSE
            else -> null
        }
    }
}
