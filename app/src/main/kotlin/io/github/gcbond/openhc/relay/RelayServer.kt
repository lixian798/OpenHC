package io.github.gcbond.openhc.relay

import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.PcmByteOrder
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket

/**
 * 中转手机侧的服务端：监听一条 TCP，等车机瘦客户端连上来，然后把音视频帧发过去、把车机回传的输入收下。
 *
 * 线程：accept/读各在自己的守护线程；[sendVideo]/[sendAudio] 可能从协议线程调用，内部对 out 串行化。
 * 只服务一个车机连接（断开后等下一次连入）。
 */
class RelayServer(
    private val port: Int,
    private val onInput: (HiSightInput) -> Unit,
    private val onControl: (Int) -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var clientSocket: Socket? = null
    @Volatile private var running = false

    // 视频发送队列：真正写 socket 由独立线程做，网络慢只堵发送线程，不拖住 HiCar 解密/协议线程。
    private val videoQueue = ArrayDeque<Pair<ByteArray, Long>>()
    private val videoLock = Object()
    private var videoWriter: Thread? = null
    @Volatile private var loggedFirstWrite = false

    /**
     * 队列上限：只留少量帧吸收 Wi-Fi 抖动（60fps 约 0.13 秒，30fps 约 0.27 秒）。
     * 真正的瓶颈是 2.4G 热点吞吐时，队列越深延迟越高，还会掩盖卡顿。
     */
    private val VIDEO_QUEUE_MAX = 8

    /** 积压清空后等下一个关键帧（IDR）再接着发，避免丢掉参考帧导致车机花屏/追帧。 */
    private var waitingKeyFrame = false

    // 音频单独一条 TCP：避免大视频帧写阻塞音频（否则声音一卡一卡）。
    private val audioPort = port + 1
    @Volatile private var audioServer: ServerSocket? = null
    @Volatile private var audioOut: OutputStream? = null
    @Volatile private var audioClient: Socket? = null

    // 音频配置变了才发 CONFIG 帧：每个渠道（route）各自记一份
    private val lastCfg = HashMap<Int, Int>()

    fun start() {
        if (running) return
        running = true
        Thread({ acceptLoop() }, "RelayServer-$port").apply { isDaemon = true }.start()
        Thread({ acceptAudioLoop() }, "RelayServer-audio-$audioPort").apply { isDaemon = true }.start()
        videoWriter = Thread({ videoWriteLoop() }, "RelayServer-video-writer").apply { isDaemon = true }
        videoWriter?.start()
    }

    /** 音频通道：只把音频推给车机，车机不发东西；独立于视频通道避免互相阻塞。 */
    private fun acceptAudioLoop() {
        try {
            val ss = ServerSocket(audioPort)
            audioServer = ss
            log("中转音频端口已监听 $audioPort")
            while (running) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                val old = audioClient
                audioClient = s
                try { s.tcpNoDelay = true } catch (_: Exception) {}
                try { s.sendBufferSize = maxOf(s.sendBufferSize, 128 * 1024) } catch (_: Exception) {}
                audioOut = BufferedOutputStream(s.getOutputStream(), 16 * 1024)
                lastCfg.clear() // 新通道连上后重发一次音频配置
                try { old?.close() } catch (_: Exception) {}
                log("车机音频通道已连入：${s.remoteSocketAddress}")
                Thread({ readAudioAlive(s) }, "RelayServer-audio-client-${s.port}").apply { isDaemon = true }.start()
            }
        } catch (e: Exception) {
            if (running) log("音频端口异常：${e.message}")
        }
    }

    /** 音频是单向（服务端→车机），这里只读保活、检测断开；被新连接替换时退出。 */
    private fun readAudioAlive(socket: Socket) {
        try {
            val input = socket.getInputStream()
            val buf = ByteArray(1024)
            while (running && input.read(buf) >= 0) { }
        } catch (_: Exception) {
        } finally {
            if (audioClient === socket) audioOut = null
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun acceptLoop() {
        try {
            val ss = ServerSocket(port)
            server = ss
            log("中转服务已监听端口 $port，等车机连入")
            while (running) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                // 新连接直接替换旧连接（车机重装/重连时旧连接可能还没被察觉断开，不能卡住新连接）
                val old = clientSocket
                clientSocket = s
                try { s.tcpNoDelay = true } catch (_: Exception) {}
                try { s.sendBufferSize = maxOf(s.sendBufferSize, 256 * 1024) } catch (_: Exception) {}
                out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
                synchronized(videoLock) {
                    videoQueue.clear()
                    // 新连接从下一个关键帧开始发：接收端还没建好解码器，前面的 P 帧只会浪费带宽。
                    waitingKeyFrame = true
                }
                try { old?.close() } catch (_: Exception) {}
                log("车机已连入：${s.remoteSocketAddress}")
                Thread({ readInputs(s) }, "RelayServer-video-${s.port}").apply { isDaemon = true }.start()
            }
        } catch (e: Exception) {
            if (running) log("中转服务异常：${e.message}")
        }
    }

    /** 读车机发来的输入帧；连接被新连接替换或被关时退出。 */
    private fun readInputs(socket: Socket) {
        try {
            val input = DataInputStream(socket.getInputStream().buffered())
            while (running) {
                val frame = RelayProtocol.readFrame(input) ?: break
                if (frame.type == RelayProtocol.TYPE_INPUT) {
                    RelayProtocol.decodeInput(frame.payload)?.let { input0 ->
                        try { onInput(input0) } catch (e: Exception) { log("注入输入失败：${e.message}") }
                    }
                } else if (frame.type == RelayProtocol.TYPE_CTRL) {
                    frame.payload.firstOrNull()?.let { cmd ->
                        try { onControl(cmd.toInt() and 0xFF) } catch (e: Exception) { log("处理控制失败：${e.message}") }
                    }
                }
            }
        } catch (e: Exception) {
            log("车机通道读异常：${e.message}")
        } finally {
            if (clientSocket === socket) out = null
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /** 视频帧只入队（协议线程不做网络写）；真正的写由 [videoWriteLoop] 独立线程做。 */
    fun sendVideo(frame: ByteArray, ptsUs: Long) {
        if (out == null) return
        synchronized(videoLock) {
            if (waitingKeyFrame) {
                if (!isKeyFrame(frame)) return
                waitingKeyFrame = false
                videoQueue.clear()
                videoQueue.addLast(frame to ptsUs)
                videoLock.notifyAll()
                return
            }
            if (videoQueue.size >= VIDEO_QUEUE_MAX) {
                // 积压：整队作废，清空后从下一个关键帧重新开始（丢旧 P 帧会让车机一直花屏到下一个关键帧）。
                val dropped = videoQueue.size
                videoQueue.clear()
                if (isKeyFrame(frame)) {
                    videoQueue.addLast(frame to ptsUs)
                    noteBacklog("视频积压，丢弃 $dropped 帧，从当前关键帧重新开始")
                } else {
                    waitingKeyFrame = true
                    noteBacklog("视频积压，丢弃 $dropped 帧，等下一个关键帧")
                    return
                }
            } else {
                videoQueue.addLast(frame to ptsUs)
            }
            videoLock.notifyAll()
        }
    }

    private var lastBacklogLogMs = 0L

    private fun noteBacklog(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastBacklogLogMs >= 1000) {
            lastBacklogLogMs = now
            log(msg)
        }
    }

    /** 判断一帧 Annex-B H.264 里有没有 IDR 关键帧（NAL 类型 5）。 */
    private fun isKeyFrame(frame: ByteArray): Boolean {
        val n = frame.size
        var i = 0
        while (i + 3 < n) {
            if (frame[i].toInt() == 0 && frame[i + 1].toInt() == 0) {
                if (frame[i + 2].toInt() == 1) {
                    if (i + 3 < n && (frame[i + 3].toInt() and 0x1F) == 5) return true
                    i += 3
                    continue
                }
                if (frame[i + 2].toInt() == 0 && i + 4 < n && frame[i + 3].toInt() == 1) {
                    if ((frame[i + 4].toInt() and 0x1F) == 5) return true
                    i += 4
                    continue
                }
            }
            i++
        }
        return false
    }

    private fun videoWriteLoop() {
        while (running) {
            val item = synchronized(videoLock) {
                if (videoQueue.isEmpty()) {
                    try { videoLock.wait(100) } catch (_: InterruptedException) {}
                    null
                } else {
                    videoQueue.removeFirst()
                }
            } ?: continue
            val o = out ?: continue
            try {
                RelayProtocol.writeVideoFrame(o, item.second, item.first)
                if (!loggedFirstWrite) {
                    loggedFirstWrite = true
                    log("视频发送线程已开始写帧")
                }
            } catch (e: Exception) {
                log("发视频失败：${e.message}")
                out = null
            }
        }
    }

    fun sendAudio(packet: AudioPacket) {
        val o = audioOut ?: return
        if (!packet.playable) return
        val route = RelayProtocol.routeCode(packet.route)
        val codec = if (packet.codec == AudioCodec.AAC) 1 else 0
        val sr = packet.stream.sampleRate
        val ch = packet.stream.channels
        val bits = packet.stream.bitsPerSample
        val be = if (packet.byteOrder == PcmByteOrder.BIG_ENDIAN) 1 else 0
        val cfg = (codec shl 24) xor (sr shl 0) xor (ch shl 8) xor (bits shl 16) xor (be shl 20) // 仅用于判变化（每个渠道各自记）
        try {
            if (lastCfg[route] != cfg) {
                RelayProtocol.writeFrame(o, RelayProtocol.TYPE_AUDIO_CONFIG, RelayProtocol.audioConfig(route, codec, sr, ch, bits, be))
                lastCfg[route] = cfg
            }
            RelayProtocol.writeFrame(o, RelayProtocol.TYPE_AUDIO, RelayProtocol.audioPayload(route, packet.copyPayload(), System.nanoTime() / 1000))
        } catch (e: Exception) { log("发音频失败：${e.message}"); audioOut = null }
    }

    /** 给接收端发一条控制指令（走视频通道）：中转端停止 / 让接收端回桌面。连接不在时忽略。 */
    fun sendControl(cmd: Int) {
        val o = out ?: return
        try { RelayProtocol.writeFrame(o, RelayProtocol.TYPE_CTRL, byteArrayOf(cmd.toByte())) }
        catch (e: Exception) { log("发控制失败：${e.message}"); out = null }
    }

    fun stop() {
        // 先告诉接收端这次是正常结束：让它退出投屏，别停在最后一帧。
        sendControl(RelayProtocol.CMD_REMOTE_STOP)
        try { Thread.sleep(80) } catch (_: InterruptedException) {} // 留一点时间把 STOP 帧发出去，再关连接
        running = false
        synchronized(videoLock) { videoQueue.clear(); waitingKeyFrame = false; videoLock.notifyAll() }
        out = null
        audioOut = null
        try { clientSocket?.close() } catch (_: Exception) {}
        try { audioClient?.close() } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
        try { audioServer?.close() } catch (_: Exception) {}
        clientSocket = null
        audioClient = null
        server = null
        audioServer = null
    }
}

/** 视频旁路：把解密后的 H.264 帧交给 [onFrame]（帧缓冲会被复用，[AccessUnit.copyBytes] 已复制一份）。 */
class RemoteVideoSink(private val onFrame: (ByteArray, Long) -> Unit) : AccessUnitSink {
    override fun onAccessUnit(unit: AccessUnit) {
        onFrame(unit.copyBytes(), unit.presentationTimeUs)
    }
}

/** 音频旁路：把解密后的音频包交给 [onPacket]。 */
class RemoteAudioSink(private val onPacket: (AudioPacket) -> Unit) : AudioStreamListener {
    override fun onAudioPacket(packet: AudioPacket) = onPacket(packet)
}
