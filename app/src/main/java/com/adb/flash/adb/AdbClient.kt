/*
 * ADB工具箱 - ADB 连接薄包装层
 * 自研业务封装，以 GNU GPL-3.0 协议开源发布；底层 ADB 协议来自
 * cgutman/AdbLib（BSD-3-Clause），版权与许可见
 * assets/licenses/LICENSE-AdbLib-BSD-3-Clause.txt。
 *
 * 封装：TCP 握手、RSA 密钥持久化、shell 命令、root 请求、sync 推送。
 */
package com.adb.flash.adb

import com.cgutman.adblib.AdbConnection
import com.cgutman.adblib.AdbCrypto
import com.cgutman.adblib.AdbProtocol
import com.cgutman.adblib.AdbStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** sync 服务端返回 FAIL 时携带的错误。 */
class AdbSyncException(message: String) : IOException(message)

class AdbClient(
    private val host: String,
    private val port: Int,
    keyDir: File
) {
    private var socket: Socket? = null
    private var conn: AdbConnection? = null
    private val crypto: AdbCrypto = loadOrGenerateCrypto(keyDir)

    val isConnected: Boolean get() = conn != null

    /** 对端宣告的单帧最大 payload；握手未完成时回退 4096。 */
    fun maxData(): Int = requireConn().maxDataSafe()

    /** 诊断用：单帧包长。 */
    fun diagnosticInfo(): String = "maxPayload=${maxData()}"

    /** 建立 TCP + ADB 握手。connectTimeoutMs 为 TCP 连接超时。 */
    fun connect(connectTimeoutMs: Int) {
        val s = Socket()
        s.tcpNoDelay = true
        // 放大发送缓冲，避免大文件连发时发送侧缓冲过小造成阻塞/断连（与对照包一致）。
        try { s.sendBufferSize = 1024 * 1024 } catch (_: Throwable) {}
        s.connect(InetSocketAddress(host, port), connectTimeoutMs)
        val c = AdbConnection.create(s, crypto)
        c.connect()
        socket = s
        conn = c
    }

    /** 执行 shell 命令；老固件不关流，用停滞超时兜底读取。 */
    fun shell(command: String, stallTimeoutMs: Long = 8000L): ShellResult {
        val stream = requireConn().open("shell:$command")
        val out = StringBuilder()
        val reader = Thread {
            try {
                while (true) {
                    val chunk = stream.read() ?: break
                    out.append(String(chunk, Charsets.UTF_8))
                }
            } catch (_: Throwable) {
                // 流关闭或异常，退出读取循环
            }
        }.apply { isDaemon = true; start() }
        reader.join(stallTimeoutMs)
        closeQuietly(stream)
        return ShellResult(out.toString().trim(), 0)
    }

    /** 请求 adbd 重启为 root，返回设备回显原文。 */
    fun requestRoot(): String {
        val stream = requireConn().open("root:")
        val out = StringBuilder()
        val reader = Thread {
            try {
                while (true) {
                    val chunk = stream.read() ?: break
                    out.append(String(chunk, Charsets.UTF_8))
                }
            } catch (_: Throwable) {}
        }.apply { isDaemon = true; start() }
        reader.join(4000)
        closeQuietly(stream)
        return out.toString().trim()
    }

    /**
     * sync 推送本地文件到车机。
     * 帧格式与 AOSP/对照一致：SEND(路径,0644) → DATA 分块 → DONE → 读 OKAY。
     * WRITE 帧由 AdbProtocol.generateWrite 直接封装后写入原始输出流，
     * 不经过 AdbStream.write 的 writeReady 等待（兼容老 adbd）。
     */
    fun push(file: File, remote: String, onProgress: ((written: Long) -> Unit)? = null) {
        val stream = requireConn().open("sync:")
        val out = requireConn().rawOutputStream
        val localId = stream.localId
        val remoteId = stream.remoteId
        val maxData = requireConn().maxDataSafe()
        // DATA 净荷：整帧（8 字节 sync 头 + 数据）必须 ≤ maxData，保底 1024。
        val chunk = maxOf(1024, minOf(maxData - 8, 65536))

        // SEND：路径 + 八进制权限串
        val namePayload = "$remote,0644".toByteArray(Charsets.UTF_8)
        writeRawFrame(out, localId, remoteId, buildSyncFrame("SEND", namePayload))

        // DATA 分块
        val buf = ByteArray(chunk)
        var written = 0L
        file.inputStream().use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                val data = if (n == buf.size) buf else buf.copyOf(n)
                writeRawFrame(out, localId, remoteId, buildSyncFrame("DATA", data))
                written += n
                onProgress?.invoke(written)
            }
        }

        // DONE：mtime（秒）
        writeRawFrame(out, localId, remoteId, buildSyncFrame("DONE", intLe((file.lastModified() / 1000).toInt())))

        // 读服务端最终响应（后台线程 + 停滞超时兜底）
        val resp = readFinalResponse(stream)
        closeQuietly(stream)
        if (resp != "OKAY") throw AdbSyncException("车机 sync 返回：$resp")
    }

    /** 组 sync 层帧：4 字节命令 + 4 字节小端长度 + payload。 */
    private fun buildSyncFrame(id: String, payload: ByteArray): ByteArray {
        val head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .put(id.toByteArray(Charsets.UTF_8))
            .putInt(payload.size)
        val frame = ByteArray(8 + payload.size)
        System.arraycopy(head.array(), 0, frame, 0, 8)
        System.arraycopy(payload, 0, frame, 8, payload.size)
        return frame
    }

    /** 把 sync 帧封装成 ADB WRITE 原始帧并写入、刷出。 */
    private fun writeRawFrame(
        out: java.io.OutputStream,
        localId: Int,
        remoteId: Int,
        syncFrame: ByteArray
    ) {
        val packet = AdbProtocol.generateWrite(localId, remoteId, syncFrame)
        out.write(packet)
        out.flush()
    }

    /** 读取 sync 最终应答命令名（OKAY/FAIL/...），带停滞超时。 */
    private fun readFinalResponse(stream: AdbStream, stallTimeoutMs: Long = 180000L): String {
        var first: ByteArray? = null
        val reader = Thread {
            try { first = stream.read() } catch (_: Throwable) {}
        }.apply { isDaemon = true; start() }
        reader.join(stallTimeoutMs)
        val b = first ?: return "NONE"
        if (b.size < 4) return "NONE"
        return String(b, 0, 4, Charsets.UTF_8)
    }

    fun close() {
        try { conn?.close() } catch (_: Throwable) {}
        try { socket?.close() } catch (_: Throwable) {}
        conn = null
        socket = null
    }

    private fun requireConn(): AdbConnection =
        conn ?: throw IOException("ADB 连接未建立")

    private fun AdbConnection.maxDataSafe(): Int =
        try { getMaxData() } catch (_: Throwable) { 4096 }

    private fun intLe(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun closeQuietly(stream: AdbStream) {
        try { stream.close() } catch (_: Throwable) {}
    }

    private companion object {
        fun loadOrGenerateCrypto(dir: File): AdbCrypto {
            val base64 = AndroidBase64()
            val priv = File(dir, "adbkey")
            val pub = File(dir, "adbkey.pub")
            if (priv.exists() && pub.exists()) {
                try {
                    return AdbCrypto.loadAdbKeyPair(base64, priv, pub)
                } catch (_: Throwable) {
                    // 旧版本 PEM 格式与裸 DER 不兼容，丢弃后重新生成。
                }
            }
            val crypto = AdbCrypto.generateAdbKeyPair(base64)
            crypto.saveAdbKeyPair(priv, pub)
            return crypto
        }
    }
}
