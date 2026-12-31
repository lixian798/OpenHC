package io.github.gcbond.openhc.connection

import android.bluetooth.BluetoothAdapter
import android.content.Context
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.usb.UsbBluetooth

/**
 * 车机的蓝牙「通道」：这台车机可以有两套完全独立的蓝牙。
 *
 * - [SYSTEM]：车机自带的蓝牙（系统 BluetoothAdapter）。正常车机走这条。
 * - [EXTERNAL]：插在 USB 上的外置蓝牙接收器（CSR8510 dongle），由本应用自己驱动协议栈。
 *
 * 为什么要有这层抽象：外置模式下**系统蓝牙的一切都不作数**——它开没开、有没有配对过设备、
 * 有没有 ACL_CONNECTED 广播，都和外置链路无关。以前应用层到处直接问 `BluetoothStatus.state(adapter)`，
 * 于是外置模式下会出现「车机蓝牙关着，打开后会自动等手机回连」「读不到车机蓝牙地址」这种
 * 完全误导车主的提示（ dongle 明明就绪，地址也读得到）。
 *
 * 现在所有和蓝牙有关的判断都走这里：
 * - 要不要判断「蓝牙开没开」→ [ready]
 * - 车机的蓝牙地址是多少 → [address]
 * - 这台手机有没有和车机连着 → [phoneConnected]
 * - 手机叫什么名字 → [phoneName]
 * - 已经配对过哪些手机 → [pairedPhones]
 *
 * 业务代码不再碰 `BluetoothAdapter`，也就不会再在外置模式下误用系统蓝牙的状态。
 */
object BluetoothChannel {

    /** 蓝牙通道的种类。 */
    enum class Kind {
        /** 车机自带的蓝牙（系统栈）。 */
        SYSTEM,

        /** 外置 USB 蓝牙接收器（本应用自建协议栈）。 */
        EXTERNAL,
    }

    /** 车主在设置里偏好外置蓝牙（开关状态）。注意：偏好不等于当前真的在用 dongle。 */
    fun preferExternal(context: Context): Boolean =
        AppSettings(context.applicationContext).externalBluetooth

    /**
     * 当前实际走哪条通道。
     *
     * 方案 A（自适应回退）：偏好外置 **且** dongle 协议栈已经就绪，才走外置；
     * 开关开着但没有 dongle / dongle 还没起来 / 起来失败，一律回退系统蓝牙，
     * 避免无外置接收器的普通手机当中转时被卡在「外置蓝牙还没就绪」而连不上手机。
     * 仅当 dongle 正在初始化（[UsbBluetooth.busy]）才算暂态，见 [externalStarting]。
     */
    fun kind(context: Context): Kind {
        val app = context.applicationContext
        return if (preferExternal(app) && UsbBluetooth.isReady()) Kind.EXTERNAL else Kind.SYSTEM
    }

    /** 现在实际走的是外置 dongle 吗。 */
    fun isExternal(context: Context): Boolean = kind(context) == Kind.EXTERNAL

    /**
     * 外置偏好已开、dongle 正在初始化（找设备 / 等权限 / 跑 HCI 栈）的暂态。
     * 这种情况下界面提示「外置蓝牙还没就绪」；若根本没插 dongle（busy 已落定），
     * 就不算暂态，按回退到系统蓝牙处理。
     */
    fun externalStarting(context: Context): Boolean =
        preferExternal(context) && !UsbBluetooth.isReady() && UsbBluetooth.busy

    /**
     * 这条通道现在能不能用。
     *
     * - 外置：dongle 协议栈起来了就算能用。它不依赖系统蓝牙开关。
     * - 系统：系统蓝牙开着才算能用。
     */
    fun ready(context: Context): Boolean = when (kind(context)) {
        Kind.EXTERNAL -> UsbBluetooth.isReady()
        Kind.SYSTEM -> systemAdapter(context)?.let { BluetoothStatus.state(it) == BluetoothStatus.State.ON } == true
    }

    /**
     * 车机这一侧的蓝牙地址（写进二维码、握手、认证用的那个）。
     *
     * - 外置：dongle 的地址。dongle 没就绪时返回 null —— 地址会自动来，
     *   这时候应该显示「外置蓝牙还没就绪」，而不是叫车主去手填地址。
     * - 系统：系统属性读到的地址；读不到时用手填的。
     */
    fun address(context: Context): String? {
        val app = context.applicationContext
        return when (kind(app)) {
            Kind.EXTERNAL -> UsbBluetooth.addressInUse(app)
            Kind.SYSTEM -> BluetoothAddressPolicy.choose(
                DeviceInfo.systemBluetoothAddress(app),
                AppSettings(app).manualBluetoothAddress,
            ).address
        }
    }

    /**
     * 选定的车机蓝牙地址 + 它的出处。
     *
     * 和 [address] 的区别：这里把「出处」也带上，界面要显示「当前使用：xx（读自车机系统）」这样的说明。
     *
     * 外置模式下**手填地址一律不采纳**：dongle 的地址是它自己的芯片地址，填一个别的地址进去，
     * 手机会去连一台不存在的设备 —— 车机这边只停在「等扫码」还不报错，最难查。
     */
    fun choice(context: Context): BluetoothChoice {
        val app = context.applicationContext
        return when (kind(app)) {
            Kind.EXTERNAL -> UsbBluetooth.addressInUse(app)
                ?.let { BluetoothChoice(it, BluetoothSource.SYSTEM_PROPERTY) }
                ?: BluetoothChoice(null, BluetoothSource.UNAVAILABLE)
            Kind.SYSTEM -> BluetoothAddressPolicy.choose(
                DeviceInfo.systemBluetoothAddress(app),
                AppSettings(app).manualBluetoothAddress,
            )
        }
    }

    /**
     * 这台手机现在有没有和车机连着蓝牙。
     *
     * - 外置：看 dongle 的链路表。
     * - 系统：用系统的隐藏接口 `BluetoothDevice.isConnected`；拿不到时返回 null（不知道）。
     *
     * 返回 null 的含义是「查不到」，调用方要区别对待「明确没连」和「不知道」。
     */
    fun phoneConnected(context: Context, address: String): Boolean? = when (kind(context)) {
        Kind.EXTERNAL -> UsbBluetooth.hasLinkTo(address)
        Kind.SYSTEM -> systemAdapter(context)?.let { systemPhoneConnected(it, address) }
    }

    /**
     * 手机在蓝牙里的名字（界面上摆给人看）。查不到时返回 null，调用方自己编一个占位。
     *
     * - 外置：dongle 自己没有「已配对设备名字」这个概念（配对关系存在我们的 link key 表里），
     *   所以返回 null，让调用方用地址编标签。
     * - 系统：查系统已配对设备列表。
     */
    fun phoneName(context: Context, address: String): String? = when (kind(context)) {
        Kind.EXTERNAL -> null
        Kind.SYSTEM -> PairedPhoneNames.nameOf(context, address)
    }

    /** 已配对过的手机（地址 + 名字）。外置模式下是 dongle 那边存了链路密钥的手机。 */
    internal fun pairedPhones(context: Context): List<PairedPhone> = when (kind(context)) {
        Kind.EXTERNAL -> UsbBluetooth.pairedAddresses(context).map { PairedPhone(it, it) }
        Kind.SYSTEM -> PairedPhoneNames.list(context)
    }

    /** 系统蓝牙适配器。外置模式下用不到它，但 Attempt 之类的结构还是要收一个（可能为 null）。 */
    fun systemAdapter(context: Context): BluetoothAdapter? =
        if (isExternal(context)) null else BluetoothStatus.adapter(context.applicationContext)

    /**
     * 系统蓝牙的开关状态，只在外置模式下才有意义（外置模式下系统蓝牙开不开都不影响链路）。
     * 外置模式一律返回 true —— 别让系统蓝牙的状态去拦住一条根本不经过它的链路。
     */
    fun systemBluetoothUsable(context: Context): Boolean =
        isExternal(context) || systemAdapter(context)?.let { BluetoothStatus.state(it) == BluetoothStatus.State.ON } == true

    /** 系统蓝牙里这台手机连没连着车机（隐藏接口）。读不到返回 null。 */
    private fun systemPhoneConnected(adapter: BluetoothAdapter, address: String): Boolean? = try {
        val device = adapter.getRemoteDevice(address)
        (android.bluetooth.BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as? Boolean)
    } catch (e: Exception) {
        null
    } catch (e: RuntimeException) {
        null
    }
}
