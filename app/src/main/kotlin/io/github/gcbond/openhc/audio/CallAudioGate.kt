package io.github.gcbond.openhc.audio

import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneCallPhase

/**
 * 挂断后拦住迟到的通话/铃声数据，避免车机一直当成还在通话。
 *
 * 由 AudioOutput 在同一把锁下调用。新通话的下行请求可能早于手机通话状态，
 * 所以虚拟 Modem 的那一路记下 AudioEvent.Requested 送来的流，按对象身份放行；
 * 普通通话和铃声按手机报的通话状态放行，挂断立刻关门。
 */
internal class CallAudioGate {
    private var phase: PhoneCallPhase? = null
    private var modem: AudioStreamInfo? = null

    fun requested(stream: AudioStreamInfo) {
        if (stream.virtualModem) modem = stream
    }

    fun closed(stream: AudioStreamInfo) {
        if (stream === modem) modem = null
    }

    fun phaseChanged(next: PhoneCallPhase) {
        phase = next
        if (next == PhoneCallPhase.IDLE) modem = null
    }

    fun accepts(route: AudioRoute, stream: AudioStreamInfo): Boolean = when {
        route == AudioRoute.CALL && stream.virtualModem -> stream === modem
        route == AudioRoute.CALL || route == AudioRoute.RINGTONE -> phase != PhoneCallPhase.IDLE
        else -> true
    }
}