/*
 * ADB工具箱 - 刷机流程引擎
 * 自研代码，以 GNU GPL-3.0 协议开源发布；底层 ADB 协议来自
 * cgutman/AdbLib（BSD-3-Clause，原作者 Cameron Gutman）。
 */
package com.adb.flash.flash

import android.content.Context
import com.adb.flash.adb.AdbClient
import com.adb.flash.adb.ShellResult
import java.io.File
import java.security.MessageDigest

/** 刷机阶段回调，全部在后台线程触发，UI 自行切回主线程。 */
interface FlashCallback {
    fun log(line: String)
    fun stage(name: String)
    fun done(ok: Boolean, message: String)
}

/** 提权结果分类。 */
private enum class RootState { SUCCESS, FAILURE, UNAVAILABLE }

/**
 * 可刷写的分区目标。
 * 写入一律走直连节点（by-name 软链接在 toybox 下会让 dd 卡住，仅用于写前核对映射）。
 */
enum class FlashTarget(
    val displayName: String,
    val node: String,
    val byName: String
) {
    RECOVERY("recovery", "/dev/block/mmcblk0p8", "recovery"),
    BOOT("boot", "/dev/block/mmcblk0p7", "boot");
}

/**
 * 刷机流程：连接 -> 请求 adb root -> 重连校验 uid -> 选镜像 -> 本地 MD5 ->
 * 推送 -> 车机端 MD5 比对 -> dd 写目标分区 -> 回读前镜像块比对。
 *
 * 提权仅走 adbd 重启为 root 路线。
 */
class FlashEngine(
    private val context: Context,
    private val host: String,
    private val port: Int = 5555,
    private val imageFile: File,
    private val target: FlashTarget = FlashTarget.RECOVERY,
    private val cb: FlashCallback
) {

    companion object {
        private const val REMOTE_DIR = "/data/local/tmp"
        private const val REMOTE_IMG = "$REMOTE_DIR/flash_img.img"
        private const val WAIT_ROOT_RETRY = 5           // adb root 后重连校验次数
        private const val ROOT_RECONNECT_INTERVAL_MS = 1500L
        private const val CONNECT_RETRY = 4             // 重建连接重试次数
        private const val CONNECT_INTERVAL_MS = 2000L
        private const val PUSH_RETRY = 3                // 镜像推送中断后重建连接重推次数
        private const val PUSH_RECONNECT_INTERVAL_MS = 1500L
        private const val PUSH_PROGRESS_STEP = 1L * 1024 * 1024
    }

    @Volatile
    private var cancelled = false

    /** 保留最近一次建立的连接，供「断开」主动关闭；无连接时为 null。 */
    @Volatile
    private var activeClient: AdbClient? = null

    fun cancel() { cancelled = true }

    /** 主动断开当前 ADB 连接；未连接时直接返回。 */
    fun disconnect() {
        activeClient?.let { try { it.close() } catch (_: Throwable) {} }
        activeClient = null
    }

    /**
     * 仅测试 ADB 连通性：握手 + 读取设备信息与当前身份，不请求 root、不推送、不写分区。
     */
    fun testConnection(onResult: (ok: Boolean, info: String) -> Unit) {
        var client: AdbClient? = null
        try {
            client = AdbClient(host, port, context.filesDir)
            client.connect(8000)
            activeClient = client
            val device = client.shell("getprop ro.product.device").output.trim()
            val model = client.shell("getprop ro.product.model").output.trim()
            val id = client.shell("id").output.trim()
            val head = if (model.isNotBlank()) model else device
            val info = if (head.isNotBlank()) "$head（$id）" else id
            onResult(true, info)
        } catch (e: Exception) {
            try { client?.close() } catch (_: Throwable) {}
            activeClient = null
            onResult(false, e.message ?: "无法连接")
        }
    }

    /** adbd 请求重启后重连校验 uid=0。单轮握手异常不整体失败。 */
    private fun reconnectAsRoot(): Triple<Boolean, AdbClient?, String> {
        var lastId = ""
        var lastErr = ""
        for (i in 1..WAIT_ROOT_RETRY) {
            if (cancelled) return Triple(false, null, "已取消")
            Thread.sleep(ROOT_RECONNECT_INTERVAL_MS)
            var c: AdbClient? = null
            try {
                c = AdbClient(host, port, context.filesDir)
                c.connect(8000)
                lastId = c.shell("id").output.trim()
                cb.log("重连 $i：id=$lastId")
                if (lastId.contains("uid=0")) return Triple(true, c, lastId)
                c.close()
            } catch (e: Exception) {
                try { c?.close() } catch (_: Throwable) {}
                lastErr = e.message ?: e.javaClass.simpleName
                cb.log("重连 $i 未就绪：$lastErr")
            }
        }
        return Triple(false, null, lastId.ifBlank { lastErr })
    }

    /** 间隔重试建立 ADB 连接并探活。 */
    private fun createWithRetry(): AdbClient? {
        for (i in 1..CONNECT_RETRY) {
            var c: AdbClient? = null
            try {
                c = AdbClient(host, port, context.filesDir)
                c.connect(8000)
                c.shell("getprop ro.product.device")
                return c
            } catch (e: Exception) {
                try { c?.close() } catch (_: Throwable) {}
                cb.log("建连 $i/$CONNECT_RETRY 失败：${e.message ?: e.javaClass.simpleName}")
                if (i < CONNECT_RETRY) Thread.sleep(CONNECT_INTERVAL_MS)
            }
        }
        return null
    }

    /** 推送后探活当前连接；半断/异常则重建。返回可用连接，失败为 null。 */
    private fun ensureAlive(client: AdbClient?): AdbClient? {
        if (client != null) {
            try {
                val out = client.shell("echo alive").output.trim()
                if (out.contains("alive")) {
                    try { cb.log("校验前身份：${client.shell("id").output.trim()}") } catch (_: Throwable) {}
                    return client
                }
                cb.log("校验前探活无响应，准备重建连接…")
            } catch (e: Exception) {
                cb.log("校验前连接异常：${e.message ?: e.javaClass.simpleName}，准备重建…")
            }
        }
        try { client?.close() } catch (_: Throwable) {}
        return createWithRetry()
    }

    /** 提权：请求 adb root，重连校验 uid=0；未取得则不做任何写操作。 */
    private fun obtainRoot(clientIn: AdbClient): Pair<Boolean, AdbClient?> {
        cb.log("先尝试 adb root …")
        val resp = clientIn.requestRoot()
        when (classifyRoot(resp)) {
            RootState.SUCCESS -> cb.log("adbd 已请求重启为 root，等待重连…")
            RootState.FAILURE -> cb.log("adb root 被拒绝：$resp")
            RootState.UNAVAILABLE -> cb.log("adbd 未返回明确 root 结论，尝试重连校验…")
        }
        try { clientIn.close() } catch (_: Throwable) {}

        val (ok, reopened, info) = reconnectAsRoot()
        if (ok) return Pair(true, reopened)

        cb.log("adb root 未生效（$info），未取得 uid=0，未写入任何分区。")
        return Pair(false, null)
    }

    private fun classifyRoot(resp: String): RootState {
        val lower = resp.lowercase()
        val denied = lower.contains("production") || lower.contains("secure") ||
            lower.contains("cannot run") || lower.contains("not allowed") ||
            lower.contains("disabled") || lower.contains("unauthorized")
        if (denied) return RootState.FAILURE
        if (resp.startsWith("restarting") || lower.contains("already") ||
            lower.contains("running as root")) return RootState.SUCCESS
        return RootState.UNAVAILABLE
    }

    /** 以 root 身份执行单条命令。 */
    private fun execRoot(client: AdbClient, cmd: String): ShellResult = client.shell(cmd)

    /**
     * 写入前核对目标分区直连节点存在，并打印 by-name 映射供人工核对；
     * 直连节点缺失则中止，不进入推送与写分区。
     */
    private fun verifyTargetNode(client: AdbClient): Boolean {
        val byNameDir = "/dev/block/platform/mtk-msdc.0/by-name"
        val map = execRoot(client, "ls -l $byNameDir/${target.byName} 2>/dev/null").output.trim()
        if (map.isNotBlank()) cb.log("分区映射：$map")
        val node = execRoot(client, "ls -l ${target.node} 2>/dev/null").output.trim()
        if (node.isBlank()) {
            cb.log("未找到直连节点 ${target.node}，已中止（未写分区）。")
            return false
        }
        cb.log("目标分区：${target.displayName} → ${target.node}")
        return true
    }

    /** 推送前预检：确认远端目录可写、打剩余空间、清掉上次半截残留。命令不可用则静默跳过。 */
    private fun precheckRemote(client: AdbClient) {
        try {
            val dir = client.shell("ls -ld $REMOTE_DIR").output.trim()
            if (dir.isNotBlank()) cb.log("远端目录：$dir")
        } catch (_: Throwable) {}
        try {
            val df = client.shell("df $REMOTE_DIR").output.trim()
            if (df.isNotBlank()) cb.log("远端空间：$df")
        } catch (_: Throwable) {}
        try { client.shell("rm -f $REMOTE_IMG $REMOTE_DIR/flash_readback.img") } catch (_: Throwable) {}
        probeTools(client)
    }

    /** 探测车机侧可用工具与连接诊断信息。 */
    private fun probeTools(client: AdbClient) {
        try { cb.log("连接诊断：${client.diagnosticInfo()}") } catch (_: Throwable) {}
        val tools = listOf("wget", "curl", "base64", "nc", "busybox", "toybox")
        for (t in tools) {
            try {
                val p = client.shell("ls /system/bin/$t /system/xbin/$t 2>/dev/null").output.trim()
                cb.log("工具 $t：${if (p.isBlank()) "无" else p}")
            } catch (_: Throwable) {
                cb.log("工具 $t：探测失败")
            }
        }
        try {
            val apps = client.shell("busybox --list 2>/dev/null").output.trim()
            if (apps.isNotBlank()) cb.log("busybox applet：${apps.replace(Regex("\\s+"), " ")}")
        } catch (_: Throwable) {}
    }

    /**
     * 推送镜像；连接中途断开则关闭、间隔重连后整包重推，最多 [PUSH_RETRY] 次。
     */
    private fun pushWithRetry(active: AdbClient?, file: File, remote: String): AdbClient? {
        var client = active
        val total = file.length()
        for (attempt in 1..PUSH_RETRY) {
            if (cancelled) return client
            if (client == null) {
                cb.log("推送前重建连接…")
                client = createWithRetry()
                if (client == null) { cb.log("无法重建连接，推送中止"); return null }
                try { cb.log("重连身份：${client.shell("id").output.trim()}") } catch (_: Throwable) {}
            }
            precheckRemote(client)
            var nextStep = 64_000L
            cb.log("推送中 → $remote（$total 字节，第 $attempt 次）…")
            try {
                client.push(file, remote) { written ->
                    if (written >= nextStep) {
                        cb.log("已推送 $written / $total 字节")
                        nextStep += PUSH_PROGRESS_STEP
                    }
                }
                cb.log("推送完成（$total 字节）")
                return client
            } catch (e: Exception) {
                cb.log("推送第 $attempt 次中断：${e.message ?: e.javaClass.simpleName}")
            }
            try { client.close() } catch (_: Throwable) {}
            client = null
            if (attempt < PUSH_RETRY && !cancelled) Thread.sleep(PUSH_RECONNECT_INTERVAL_MS)
        }
        return null
    }

    fun run() {
        var client: AdbClient? = null
        try {
            cb.stage("连接车机")
            cb.log("正在连接 $host:$port …")
            client = AdbClient(host, port, context.filesDir)
            client.connect(8000)
            val probe = client.shell("getprop ro.product.device").output.trim()
            cb.log("已连接，设备：$probe")

            cb.stage("请求临时 root")
            val (rootOk, reopened) = obtainRoot(client)
            client = reopened
            if (!rootOk) {
                cb.done(false, "adb root 未取得 uid=0，已中止。未写入任何分区。")
                return
            }
            cb.log("root 校验通过（adbd root）")

            cb.stage("校验目标分区")
            val rootClient = client
            if (rootClient == null || !verifyTargetNode(rootClient)) {
                cb.done(false, "未找到 ${target.displayName} 分区节点，已中止（未写分区）。")
                return
            }

            cb.stage("校验镜像")
            val localMd5 = md5Of(imageFile)
            cb.log("本地镜像：${imageFile.name}，${imageFile.length()} 字节")
            cb.log("本地 MD5：$localMd5")

            cb.stage("推送镜像到车机")
            val pushed = pushWithRetry(client, imageFile, REMOTE_IMG)
            if (pushed == null) {
                cb.done(false, "镜像推送多次中断，已中止（未写分区）。"); return
            }
            client = pushed
            val alive = ensureAlive(pushed)
            if (alive == null) {
                cb.done(false, "推送后连接断开且重建失败，已中止（未写分区）。"); return
            }
            client = alive
            val active = alive

            cb.stage("核对远端镜像")
            val localSize = imageFile.length()
            val remoteSize = remoteFileSize(active, REMOTE_IMG)
            cb.log("大小比对：本地 $localSize / 车机 $remoteSize 字节")
            if (remoteSize < 0) {
                cb.done(false, "车机端未找到推送的镜像文件，已中止（未写分区）。"); return
            }
            if (remoteSize != localSize) {
                cb.done(false, "镜像大小不符：本地 $localSize / 车机 $remoteSize，推送不完整，已中止（未写分区）。"); return
            }

            cb.stage("车机端 MD5 比对")
            val remoteMd5 = remoteMd5(active, REMOTE_IMG)
            cb.log("车机 MD5：$remoteMd5")
            if (remoteMd5.isBlank()) {
                cb.done(false, "车机端读取不到 MD5（大小已一致），已中止（未写分区）。"); return
            }
            if (!remoteMd5.equals(localMd5, ignoreCase = true)) {
                cb.done(false, "MD5 不一致：本地 $localMd5 / 车机 $remoteMd5，已中止（未写分区）。"); return
            }
            cb.log("MD5 一致，允许写入")

            cb.stage("写入 ${target.displayName} 分区")
            val dd = execRoot(active, "dd if=$REMOTE_IMG of=${target.node} bs=4096")
            cb.log("dd 输出：${dd.output.trim()}")
            if (dd.exitCode != 0) {
                cb.done(false, "dd 写入失败（exit=${dd.exitCode}）。"); return
            }

            cb.stage("回读校验")
            val size = imageFile.length()
            val blocks = (size + 4095) / 4096
            cb.log("回读分区前 ${blocks} 块（$size 字节）…")
            val readBack = "$REMOTE_DIR/flash_readback.img"
            execRoot(active, "dd if=${target.node} of=$readBack bs=4096 count=$blocks")
            val readBackMd5 = remoteMd5(active, readBack)
            cb.log("回读 MD5：$readBackMd5")
            if (!readBackMd5.equals(localMd5, ignoreCase = true)) {
                cb.done(false, "回读校验不一致：$localMd5 / $readBackMd5。写入可能不完整，请谨慎重启。"); return
            }
            cb.log("回读校验通过，${target.displayName} 刷写完成。")
            cb.done(true, "刷机成功：${target.displayName} 已写入并通过回读校验。")
        } catch (e: Exception) {
            cb.done(false, "流程异常：${e.message}")
        } finally {
            try { client?.close() } catch (_: Throwable) {}
        }
    }

    /**
     * 读取车机端文件字节数。解析 `ls -l` 输出中的大小列；文件不存在或读不到返回 -1。
     */
    private fun remoteFileSize(client: AdbClient, path: String): Long {
        val out = execRoot(client, "ls -l $path 2>/dev/null").output.trim()
        cb.log("远端文件：$out")
        if (out.isBlank() || out.contains("No such") || out.contains("cannot access")) return -1
        // ls -l 字段：权限 链接 属主 属组 大小 日期 时间 名称；数字列依次为链接数、大小。
        val numbers = out.split(Regex("\\s+")).filter { it.matches(Regex("\\d+")) }
        val sizeToken = if (numbers.size >= 2) numbers[1] else numbers.firstOrNull()
        return sizeToken?.toLongOrNull() ?: -1
    }

    /**
     * 读取车机端文件 MD5。依次尝试 `md5`、`md5sum`，提取 32 位 hex；原始输出记入日志便于定位。
     */
    private fun remoteMd5(client: AdbClient, path: String): String {
        for (cmd in listOf("md5", "md5sum")) {
            val out = execRoot(client, "$cmd $path").output.trim()
            if (out.isNotBlank()) cb.log("$cmd 原始输出：${out.take(200)}")
            val m = Regex("[0-9a-fA-F]{32}").find(out)
            if (m != null) return m.value
        }
        return ""
    }

    private fun md5Of(file: File): String {
        val md = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
