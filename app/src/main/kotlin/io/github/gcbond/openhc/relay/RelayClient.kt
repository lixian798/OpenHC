package io.github.gcbond.openhc.relay

import io.github.gcbond.openhc.core.hisight.HiSightInput
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 车机瘦客户端：连中转手机的 [RelayServer]，收视频/音频帧、回传输入。
 *
 * 跑在独立守护线程；[sendInput] 可在主线程调用，内部对 out 串行化。
 */
class RelayClient(
    private val host: String,
    private val port: Int,
    /** [bytes] 只在回调期间有效（复用同一缓冲），[length] 是本帧有效长度；解码方须在回调返回前复制走。 */
    private val onVideo: (bytes: ByteArray, length: Int, ptsUs: Long) -> Unit,
    private val onAudioConfig: (route: Int, codec: Int, sampleRate: Int, channels: Int, bits: Int, byteOrder: Int) -> Unit,
    private val onAudio: (route: Int, bytes: ByteArray, tsUs: Long) -> Unit,
    /** 中转端发来的控制指令（[RelayProtocol.CMD_REMOTE_STOP] / [RelayProtocol.CMD_REMOTE_HOME]）。 */
    private val onRemoteControl: (cmd: Int) -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    @Volatile private var socket: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var running = false
    private var writer: Thread? = null
    private val outQueue = java.util.concurrent.LinkedBlockingQueue<Pair<Int, ByteArray>>(256)

    fun start() {
        if (running) return
        running = true
        Thread({ runLoop() }, "RelayClient-read").apply { isDaemon = true }.start()
        Thread({ audioLoop() }, "RelayClient-audio").apply { isDaemon = true }.start()
        writer = Thread({ runWriter() }, "RelayClient-write").apply { isDaemon = true }
        writer?.start()
    }

    /** 音频通道（port+1）：只收音频，和视频分开，避免被大视频帧顶住导致一卡一卡。 */
    private fun audioLoop() {
        while (running) {
            try {
                val s = Socket()
                s.connect(InetSocketAddress(host, port + 1), CONNECT_TIMEOUT_MS)
                try { s.tcpNoDelay = true } catch (_: Exception) {}
                try { s.receiveBufferSize = maxOf(s.receiveBufferSize, 64 * 1024) } catch (_: Exception) {}
                val input = DataInputStream(BufferedInputStream(s.getInputStream(), 32 * 1024))
                log("已连上中转音频通道 $host:${port + 1}")
                while (running) {
                    val frame = RelayProtocol.readFrame(input) ?: break
                    val p = frame.payload
                    when (frame.type) {
                        RelayProtocol.TYPE_AUDIO_CONFIG -> if (p.size >= RelayProtocol.AUDIO_CONFIG_BYTES) {
                            onAudioConfig(p[0].toInt() and 0xFF, p[1].toInt(), readInt(p, 2), p[6].toInt(), p[7].toInt(), p[8].toInt())
                        }
                        RelayProtocol.TYPE_AUDIO -> if (p.size >= RelayProtocol.AUDIO_HEAD_BYTES) {
                            onAudio(p[0].toInt() and 0xFF, p.copyOfRange(RelayProtocol.AUDIO_HEAD_BYTES, p.size), readLong(p, 1))
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) log("音频通道异常，${RECONNECT_MS} 毫秒后重连：${e.message}")
            }
            if (running) {
                try { Thread.sleep(RECONNECT_MS) } catch (_: InterruptedException) { break }
            }
        }
    }

    /** 写线程：把输入帧真正写到 socket（主线程只入队，避免 NetworkOnMainThreadException）。 */
    private fun runWriter() {
        while (running) {
            val payload = try { outQueue.take() } catch (_: InterruptedException) { break }
            val o = out ?: continue
            try { RelayProtocol.writeFrame(o, payload.first, payload.second) }
            catch (e: Exception) { log("发帧失败：" + e) }
        }
    }

    private fun runLoop() {
        while (running) {
            try {
                val s = Socket()
                s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                try { s.tcpNoDelay = true } catch (_: Exception) {}
                try { s.receiveBufferSize = maxOf(s.receiveBufferSize, 256 * 1024) } catch (_: Exception) {}
                socket = s
                out = BufferedOutputStream(s.getOutputStream(), 16 * 1024)
                log("已连上中转手机 $host:$port")
                val input = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
                var videoBuf = ByteArray(0) // 视频帧复用缓冲：避免老车机每帧分配几十 KB 触发 GC 卡顿
                while (running) {
                    // 视频帧占绝大多数：这里按帧头直接读，少一次整帧分配/拷贝（老车机 GC 抖动的主要来源之一）。
                    val type = input.read()
                    if (type < 0) break
                    val len = input.readInt()
                    if (len < 0 || len > RelayProtocol.MAX_FRAME) throw IOException("帧长度非法：$len")
                    when (type) {
                        RelayProtocol.TYPE_VIDEO -> {
                            if (len >= 8) {
                                val ptsUs = input.readLong()
                                val n = len - 8
                                if (videoBuf.size < n) {
                                    videoBuf = ByteArray(maxOf(n, videoBuf.size + videoBuf.size / 2 + 4096))
                                }
                                input.readFully(videoBuf, 0, n)
                                onVideo(videoBuf, n, ptsUs)
                            } else {
                                skipFully(input, len)
                            }
                        }
                        RelayProtocol.TYPE_CTRL -> {
                            if (len >= 1) {
                                val cmd = input.readUnsignedByte()
                                if (len > 1) skipFully(input, len - 1)
                                onRemoteControl(cmd)
                            } else {
                                skipFully(input, len)
                            }
                        }
                        RelayProtocol.TYPE_AUDIO_CONFIG -> {
                            if (len >= RelayProtocol.AUDIO_CONFIG_BYTES) {
                                val route = input.readUnsignedByte()
                                val codec = input.readUnsignedByte()
                                val sr = input.readInt()
                                val ch = input.readUnsignedByte()
                                val bits = input.readUnsignedByte()
                                val be = input.readUnsignedByte()
                                if (len > RelayProtocol.AUDIO_CONFIG_BYTES) skipFully(input, len - RelayProtocol.AUDIO_CONFIG_BYTES)
                                onAudioConfig(route, codec, sr, ch, bits, be)
                            } else {
                                skipFully(input, len)
                            }
                        }
                        RelayProtocol.TYPE_AUDIO -> {
                            if (len >= RelayProtocol.AUDIO_HEAD_BYTES) {
                                val route = input.readUnsignedByte()
                                val tsUs = input.readLong()
                                val sample = ByteArray(len - RelayProtocol.AUDIO_HEAD_BYTES)
                                input.readFully(sample)
                                onAudio(route, sample, tsUs)
                            } else {
                                skipFully(input, len)
                            }
                        }
                        else -> skipFully(input, len)
                    }
                }
            } catch (e: Exception) {
                if (running) log("中转连接异常，${RECONNECT_MS} 毫秒后重连：${e.message}")
            } finally {
                out = null
                try { socket?.close() } catch (_: Exception) {}
                socket = null
            }
            if (running) {
                try { Thread.sleep(RECONNECT_MS) } catch (_: InterruptedException) { break }
            }
        }
        log("中转客户端已停止")
    }

    fun sendInput(input: HiSightInput) {
        if (out == null) {
            log("发输入但中转连接不在")
            return
        }
        val payload = RelayProtocol.encodeInput(input) // 纯计算，主线程可做
        if (!outQueue.offer(RelayProtocol.TYPE_INPUT to payload)) log("输入队列满，丢弃一帧输入")
    }

    /** 发一条控制指令给中转端（如远程停止）。主线程只入队，由写线程发送。 */
    fun sendControl(cmd: Int) {
        if (out == null) return
        if (!outQueue.offer(RelayProtocol.TYPE_CTRL to byteArrayOf(cmd.toByte()))) log("控制队列满")
    }

    /** 先给中转端发「远程停止」再关闭（真正断掉中转端的 HiCar 连接）。 */
    fun stopRemoteAndClose() {
        Thread({
            val o = out
            if (o != null) {
                try {
                    RelayProtocol.writeFrame(o, RelayProtocol.TYPE_CTRL, byteArrayOf(RelayProtocol.CTRL_STOP.toByte()))
                } catch (_: Exception) {
                }
                try { Thread.sleep(80) } catch (_: InterruptedException) {}
            }
            close()
        }, "RelayStopRemote").apply { isDaemon = true }.start()
    }

    fun close() {
        running = false
        out = null
        try { writer?.interrupt() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    private fun skipFully(input: DataInputStream, n: Int) {
        var left = n
        while (left > 0) {
            val skipped = try { input.skipBytes(left) } catch (_: IOException) { -1 }
            if (skipped > 0) {
                left -= skipped
            } else {
                if (input.read() < 0) break
                left--
            }
        }
    }

    private fun readLong(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }
    private fun readInt(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private companion object {
        /** 连接超时：对端还没起来时别让线程卡到系统默认的几十秒。 */
        const val CONNECT_TIMEOUT_MS = 1500

        /** 断开后重连间隔：原来固定 2 秒，接收端进入投屏/中途抖动时等待太久。 */
        const val RECONNECT_MS = 400L
    }
}
