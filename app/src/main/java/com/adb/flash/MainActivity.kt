/*
 * ADB工具箱
 * 自研代码，以 GNU GPL-3.0 协议开源发布；
 * 不包含任何第三方成品源码、资源或文案。
 */
package com.adb.flash

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.method.ScrollingMovementMethod
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import com.adb.flash.flash.FlashCallback
import com.adb.flash.flash.FlashEngine
import com.adb.flash.flash.FlashTarget
import java.io.File

class MainActivity : Activity() {

    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var tvImage: TextView
    private lateinit var tvImageLabel: TextView
    private lateinit var rgTarget: RadioGroup
    private lateinit var tvStage: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnStart: Button
    private lateinit var btnCancel: Button
    private lateinit var btnTest: Button
    private lateinit var btnDisconnect: Button

    private var imageUri: Uri? = null
    private var imageFile: File? = null
    private var engine: FlashEngine? = null
    private var probeEngine: FlashEngine? = null
    private var worker: Thread? = null
    private val logBuilder = StringBuilder()

    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())

    companion object {
        private const val REQ_PICK = 1001
        private const val PREFS = "adb_flash_prefs"
        private const val KEY_AGREED = "disclaimer_agreed"
        private const val COUNTDOWN_SECONDS = 10
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE)

        etHost = findViewById(R.id.etHost)
        etPort = findViewById(R.id.etPort)
        tvImage = findViewById(R.id.tvImage)
        tvImageLabel = findViewById(R.id.tvImageLabel)
        rgTarget = findViewById(R.id.rgTarget)
        tvStage = findViewById(R.id.tvStage)
        tvLog = findViewById(R.id.tvLog)
        tvLog.movementMethod = ScrollingMovementMethod()
        tvLog.setOnTouchListener { v, _ ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            false
        }
        btnStart = findViewById(R.id.btnStart)
        btnCancel = findViewById(R.id.btnCancel)
        btnTest = findViewById(R.id.btnTest)
        btnDisconnect = findViewById(R.id.btnDisconnect)

        rgTarget.setOnCheckedChangeListener { _, _ -> updateImageLabel() }

        findViewById<Button>(R.id.btnPick).setOnClickListener { pickImage() }
        btnStart.setOnClickListener { startFlash() }
        btnCancel.setOnClickListener { engine?.cancel() }
        btnTest.setOnClickListener { connectDevice() }
        btnDisconnect.setOnClickListener { disconnectDevice() }
        findViewById<Button>(R.id.btnAbout).setOnClickListener { showAbout() }

        // 仅首次进入弹出免责声明（倒计时 10 秒后可同意）。
        if (!prefs.getBoolean(KEY_AGREED, false)) {
            showDisclaimerDialog()
        }
    }

    /** 首次免责弹窗：左「退出」，右「同意并继续」，倒计时内同意按钮置灰。 */
    private fun showDisclaimerDialog() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.disclaimer_title)
            .setMessage(R.string.disclaimer_body)
            .setCancelable(false)
            .setNegativeButton(R.string.disagree) { _, _ -> finish() }
            .setPositiveButton(R.string.agree, null)
            .create()
        dialog.show()

        val agreeBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        agreeBtn.isEnabled = false
        agreeBtn.text = getString(R.string.agree_countdown, COUNTDOWN_SECONDS)
        var remaining = COUNTDOWN_SECONDS

        val tick = object : Runnable {
            override fun run() {
                if (remaining <= 0) {
                    agreeBtn.isEnabled = true
                    agreeBtn.text = getString(R.string.agree)
                    return
                }
                agreeBtn.text = getString(R.string.agree_countdown, remaining)
                remaining--
                handler.postDelayed(this, 1000)
            }
        }
        handler.post(tick)

        agreeBtn.setOnClickListener {
            prefs.edit().putBoolean(KEY_AGREED, true).apply()
            dialog.dismiss()
        }
    }

    /** 关于页：先列免责声明，再列开源声明与第三方组件署名。 */
    private fun showAbout() {
        val message = getString(R.string.disclaimer_body) + "\n\n" +
            "———————————————\n" +
            getString(R.string.about_open_source)
        AlertDialog.Builder(this)
            .setTitle(R.string.about_title)
            .setMessage(message)
            .setCancelable(true)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** 独立连接：后台握手并读取设备信息，不请求 root、不写分区，结果只写入日志区。 */
    private fun connectDevice() {
        val host = etHost.text.toString().trim()
        if (host.isBlank()) {
            Toast.makeText(this, "请填写车机地址", Toast.LENGTH_LONG).show()
            return
        }
        val port = etPort.text.toString().trim().toIntOrNull() ?: 5555

        btnTest.isEnabled = false
        appendLog("正在连接 $host:$port …")

        probeEngine = FlashEngine(
            context = this,
            host = host,
            port = port,
            imageFile = File(cacheDir, "probe.img"),
            cb = object : FlashCallback {
                override fun log(line: String) {}
                override fun stage(name: String) {}
                override fun done(ok: Boolean, message: String) {}
            }
        )
        val probe = probeEngine
        Thread {
            probe?.testConnection { ok, info ->
                runOnUiThread {
                    btnTest.isEnabled = true
                    if (ok) appendLog("连接成功：$info")
                    else appendLog("连接失败：$info")
                }
            }
        }.start()
    }

    /** 主动断开当前 ADB 连接，结果只写入日志区。 */
    private fun disconnectDevice() {
        probeEngine?.disconnect()
        appendLog("已断开 ADB 连接")
    }

    private fun pickImage() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, REQ_PICK)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        imageUri = uri
        val name = queryName(uri) ?: "selected.img"
        tvImage.text = name
        // SAF 文件不可直接取绝对路径，先把内容复制到私有缓存再交给引擎。
        imageFile = copyToCache(uri, name)
    }

    private fun queryName(uri: Uri): String? {
        return contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }

    private fun copyToCache(uri: Uri, name: String): File? {
        return try {
            val out = File(cacheDir, name)
            contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                }
            }
            out
        } catch (e: Exception) {
            Toast.makeText(this, "读取文件失败：${e.message}", Toast.LENGTH_LONG).show()
            null
        }
    }

    private fun currentTarget(): FlashTarget =
        if (rgTarget.checkedRadioButtonId == R.id.rbBoot) FlashTarget.BOOT else FlashTarget.RECOVERY

    private fun updateImageLabel() {
        tvImageLabel.text = if (currentTarget() == FlashTarget.BOOT) "Boot 镜像（.img）" else "Recovery 镜像（.img）"
    }

    private fun startFlash() {
        val file = imageFile
        val target = currentTarget()
        if (file == null || !file.exists()) {
            Toast.makeText(this, "请先选择 ${target.displayName} 镜像（.img）", Toast.LENGTH_LONG).show()
            return
        }
        val host = etHost.text.toString().trim()
        if (host.isBlank()) {
            Toast.makeText(this, "请填写车机地址", Toast.LENGTH_LONG).show()
            return
        }
        val port = etPort.text.toString().trim().toIntOrNull() ?: 5555
        beginFlash(file, host, port, target)
    }

    private fun beginFlash(file: File, host: String, port: Int, target: FlashTarget) {
        logBuilder.setLength(0)
        tvLog.text = ""
        btnStart.isEnabled = false
        btnCancel.isEnabled = true

        engine = FlashEngine(
            context = this,
            host = host,
            port = port,
            imageFile = file,
            target = target,
            cb = object : FlashCallback {
                override fun log(line: String) = appendLog(line)
                override fun stage(name: String) = runOnUiThread { tvStage.text = "阶段：$name" }
                override fun done(ok: Boolean, message: String) = runOnUiThread {
                    appendLog(message)
                    btnStart.isEnabled = true
                    btnCancel.isEnabled = false
                    Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                }
            }
        )

        worker = Thread { engine?.run() }.apply { start() }
    }

    private fun appendLog(line: String) {
        logBuilder.append(line).append('\n')
        runOnUiThread {
            tvLog.text = logBuilder.toString()
            tvLog.post { tvLog.scrollTo(0, tvLog.layout?.height ?: 0) }
        }
    }

    override fun onDestroy() {
        engine?.cancel()
        worker?.interrupt()
        super.onDestroy()
    }
}
