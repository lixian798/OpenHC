package io.github.gcbond.openhc.connection

import android.content.Context
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.wireless.PhoneLabel

/** 首页「选择设备」列表里的一台手机。 */
internal data class ConnectDevice(
    /** 蓝牙地址（大写），点它时交给车机主动回连。 */
    val address: String,
    /** 界面显示名：系统蓝牙有名字就用名字，外置蓝牙退成打码地址。 */
    val label: String,
    /** 是不是最近一次无线连成功的那台。 */
    val lastUsed: Boolean,
    /** 当前蓝牙通道里还存着它的配对记录。 */
    val paired: Boolean,
)

/**
 * 首页设备列表的数据来源：把「无线连成功过的手机」和「当前蓝牙通道已配对的手机」合并去重。
 * - 连成功过的排前面（最近的在前），这样多台手机切换时最常用的就在第一行；
 * - 外置蓝牙的配对记录来自 dongle 的链路密钥表，系统蓝牙来自系统配对列表；
 * - 过滤掉本机 dongle / 车机自己的地址，避免把车机当成可拨设备。
 */
internal object ConnectDeviceList {

    fun load(context: Context): List<ConnectDevice> {
        val app = context.applicationContext
        val prefs = WirelessPreferences(app)
        val last = prefs.lastPhone?.trim()?.uppercase().orEmpty()
        val self = try {
            BluetoothChannel.address(app)?.trim()?.uppercase().orEmpty()
        } catch (_: Exception) {
            ""
        }
        val paired = try {
            BluetoothChannel.pairedPhones(app)
        } catch (_: Exception) {
            emptyList()
        }
        val pairedByAddress = LinkedHashMap<String, PairedPhone>()
        for (p in paired) {
            val key = p.address.trim().uppercase()
            if (key.isEmpty() || key == self) continue
            if (!pairedByAddress.containsKey(key)) pairedByAddress[key] = p
        }

        val result = LinkedHashMap<String, ConnectDevice>()
        // 最近连成功的在前。
        for (address in prefs.knownPhoneList.asReversed()) {
            val key = address.trim().uppercase()
            if (key.isEmpty() || key == self || result.containsKey(key)) continue
            result[key] = ConnectDevice(
                address = key,
                label = labelOf(app, key, pairedByAddress[key]),
                lastUsed = key == last,
                paired = pairedByAddress.containsKey(key),
            )
        }
        // 其余已配对的手机（可能还没用 OpenHC 连成功过，但 dongle / 系统里已有配对）。
        for ((key, p) in pairedByAddress) {
            if (result.containsKey(key)) continue
            result[key] = ConnectDevice(
                address = key,
                label = labelOf(app, key, p),
                lastUsed = key == last,
                paired = true,
            )
        }
        return result.values.toList()
    }

    private fun labelOf(context: Context, address: String, paired: PairedPhone?): String {
        val pairedName = paired?.name?.trim().orEmpty()
        if (pairedName.isNotEmpty() && !pairedName.equals(address, ignoreCase = true)) return pairedName
        return PhoneLabel.of(context, address)
    }
}