package com.nokagrid.lite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

data class GridBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun pctToAbs(px: Int, py: Int): Pair<Int, Int> {
        val x = left + ((right - left) * px.coerceIn(1, 99) / 100)
        val y = top + ((bottom - top) * py.coerceIn(1, 99) / 100)
        return x to y
    }
}

data class TapStep(val pctX: Int, val pctY: Int, val waitSec: Int)

class GridService : Service() {

    private var workerThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var overlayRoot: LinearLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var pickerOverlay: FrameLayout? = null
    private var isOverlayExpanded = false
    private var selectedSlotIdx = -1

    companion object {
        const val PREFS_NAME = "nokagrid_prefs"
        private const val CHANNEL_ID = "nokagrid_lite_channel"
        private const val NOTIF_ID = 2001

        @Volatile
        var isRunning: Boolean = false

        val slotStates = ConcurrentHashMap<String, String>()
        val pausedForVerify = ConcurrentHashMap<String, Boolean>()
        private val logLines = ArrayDeque<String>()
        var onUpdateListener: (() -> Unit)? = null

        fun appendLog(msg: String) {
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            synchronized(logLines) {
                logLines.addLast("[$time] $msg")
                while (logLines.size > 80) logLines.removeFirst()
            }
            onUpdateListener?.invoke()
        }

        fun clearLogs() {
            synchronized(logLines) { logLines.clear() }
            onUpdateListener?.invoke()
        }

        fun getLogsText(): String {
            synchronized(logLines) {
                return if (logLines.isEmpty()) "พร้อมทำงาน..." else logLines.joinToString("\n")
            }
        }

        fun runRoot(cmd: String): String {
            val out = StringBuilder()
            var proc: Process? = null
            try {
                proc = ProcessBuilder("su").redirectErrorStream(true).start()
                DataOutputStream(proc.outputStream).use { os ->
                    os.writeBytes("$cmd\nexit\n")
                    os.flush()
                }
                BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        out.append(line).append('\n')
                    }
                }
                proc.waitFor(12, TimeUnit.SECONDS)
            } catch (e: Exception) {
                out.append("ERR: ").append(e.message)
            } finally {
                proc?.destroy()
            }
            return out.toString()
        }

        fun sendDiscord(context: Context, message: String) {
            val urlStr = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString("discord_webhook", "")?.trim().orEmpty()
            if (!urlStr.startsWith("http")) return

            thread(name = "DiscordNotify") {
                try {
                    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 8000
                        readTimeout = 8000
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                        setRequestProperty("User-Agent", "NokaGridLite/1.0")
                    }
                    val body = JSONObject().put("content", message).toString()
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    conn.responseCode
                    conn.disconnect()
                } catch (_: Exception) {
                }
            }
        }

        fun getPackages(context: Context): List<String> {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString("packages", "free.noka0\nfree.noka1\nfree.noka2\nfree.noka3")
                ?: "free.noka0"
            return raw.split(Regex("[\\s,]+")).filter { it.isNotBlank() }.take(4)
        }

        fun parseScriptSteps(context: Context): List<TapStep> {
            val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString("script_steps", "")?.trim().orEmpty()
            if (raw.isEmpty()) return emptyList()
            val list = mutableListOf<TapStep>()
            for (line in raw.lines()) {
                val parts = line.trim().split(Regex("[,\\s]+")).filter { it.isNotBlank() }
                if (parts.size >= 2) {
                    val px = parts[0].toIntOrNull() ?: continue
                    val py = parts[1].toIntOrNull() ?: continue
                    val wait = parts.getOrNull(2)?.toIntOrNull()?.coerceIn(1, 30) ?: 2
                    if (px in 1..99 && py in 1..99) {
                        list.add(TapStep(px, py, wait))
                    }
                }
            }
            return list
        }

        @Suppress("DEPRECATION")
        fun getTargetScreenSize(context: Context): Pair<Int, Int> {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val rawW: Int
            val rawH: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.currentWindowMetrics.bounds
                rawW = b.width()
                rawH = b.height()
            } else {
                val dm = DisplayMetrics()
                wm.defaultDisplay.getRealMetrics(dm)
                rawW = dm.widthPixels
                rawH = dm.heightPixels
            }
            val landscapeGrid = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean("landscape_grid", true)
            return if (landscapeGrid) {
                max(rawW, rawH) to min(rawW, rawH)
            } else {
                min(rawW, rawH) to max(rawW, rawH)
            }
        }

        fun getSlotBounds(context: Context, index: Int, total: Int): GridBounds {
            val (w, h) = getTargetScreenSize(context)
            val halfW = w / 2
            val halfH = h / 2
            return when {
                total <= 1 -> GridBounds(0, 0, w, h)
                total == 2 -> {
                    if (index == 0) GridBounds(0, 0, halfW, h) else GridBounds(halfW, 0, w, h)
                }
                else -> when (index % 4) {
                    0 -> GridBounds(0, 0, halfW, halfH)
                    1 -> GridBounds(halfW, 0, w, halfH)
                    2 -> GridBounds(0, halfH, halfW, h)
                    else -> GridBounds(halfW, halfH, w, h)
                }
            }
        }

        fun getFreeRamMb(): Int {
            val raw = runRoot("grep -i 'MemAvailable:' /proc/meminfo")
            val kb = Regex("\\d+").find(raw)?.value?.toLongOrNull() ?: return -1
            return (kb / 1024L).toInt()
        }

        fun getRamSummary(): String {
            val raw = runRoot("grep -iE 'MemTotal|MemAvailable' /proc/meminfo")
            var totalKb = 0L
            var availKb = 0L
            for (line in raw.lines()) {
                val n = Regex("\\d+").find(line)?.value?.toLongOrNull() ?: continue
                if (line.startsWith("MemTotal", true)) totalKb = n
                if (line.startsWith("MemAvailable", true)) availKb = n
            }
            if (totalKb <= 0L) return "RAM --"
            val usedGb = (totalKb - availKb) / 1048576.0
            val totalGb = totalKb / 1048576.0
            return String.format(Locale.US, "RAM %.1f / %.1f GB (ว่าง %d MB)", usedGb, totalGb, (availKb / 1024L).toInt())
        }

        fun enableFreeformSystem() {
            runRoot(
                "settings put global enable_freeform_support 1; " +
                    "settings put global force_resizable_activities 1"
            )
        }

        fun tilePackageToSlot(context: Context, pkg: String, index: Int, total: Int): Boolean {
            val b = getSlotBounds(context, index, total)
            val taskIds = LinkedHashSet<Int>()

            val stackOut = runRoot("am stack list 2>/dev/null")
            val stackRx = Regex("taskId=(\\d+):\\s*[^\\n]*${Regex.escape(pkg)}")
            for (m in stackRx.findAll(stackOut)) {
                m.groupValues[1].toIntOrNull()?.let { taskIds.add(it) }
            }

            val dumpOut = runRoot(
                "dumpsys activity activities 2>/dev/null | grep -E 'Task\\{|TaskRecord\\{' | grep '$pkg'"
            )
            val dumpRx = Regex("#(\\d+)\\b")
            for (m in dumpRx.findAll(dumpOut)) {
                m.groupValues[1].toIntOrNull()?.let { taskIds.add(it) }
            }

            if (taskIds.isEmpty()) return false

            val cmds = StringBuilder()
            for (tid in taskIds) {
                cmds.append("am task resizeable $tid 3 2>/dev/null; ")
                cmds.append("cmd activity task set-windowing-mode $tid 5 2>/dev/null; ")
                cmds.append("am task resize $tid ${b.left} ${b.top} ${b.right} ${b.bottom} 2>/dev/null; ")
                cmds.append("cmd activity task resize $tid ${b.left} ${b.top} ${b.right} ${b.bottom} 2>/dev/null; ")
            }
            runRoot(cmds.toString())
            return true
        }

        fun tileAllPackages(context: Context) {
            enableFreeformSystem()
            val pkgs = getPackages(context)
            var count = 0
            pkgs.forEachIndexed { i, pkg ->
                if (tilePackageToSlot(context, pkg, i, pkgs.size)) count++
            }
            appendLog("จัดเรียงหน้าต่าง Freeform 2x2 สำเร็จ ($count/${pkgs.size} จอ)")
        }

        fun runScriptTapSequence(context: Context, pkg: String, index: Int, total: Int) {
            val steps = parseScriptSteps(context)
            if (steps.isEmpty()) {
                appendLog("[$pkg] ข้ามรันสคริปต์ (ยังไม่ได้ตั้งพิกัด %)")
                return
            }
            val bounds = getSlotBounds(context, index, total)
            appendLog("[$pkg] เริ่มกดรันสคริปต์ (${steps.size} จุด) ในช่อง #${index + 1}")

            // แตะขอบบนหน้าต่างเพื่อดึงโฟกัสช่องนี้ก่อน
            val (fx, fy) = bounds.pctToAbs(50, 50)
            runRoot("input tap $fx $fy")
            Thread.sleep(600L)

            for ((sIdx, step) in steps.withIndex()) {
                val (ax, ay) = bounds.pctToAbs(step.pctX, step.pctY)
                val jx = ax + Random.nextInt(-3, 4)
                val jy = ay + Random.nextInt(-3, 4)
                runRoot("input tap $jx $jy")
                appendLog("[$pkg] จุดที่ ${sIdx + 1}: แตะ ($jx, $jy) [${step.pctX}%,${step.pctY}%]")
                Thread.sleep(step.waitSec * 1000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafe("NokaGrid Lite กำลังเริ่มต้น...")
        acquireWakeLock()
        mainHandler.post { setupOverlayIfAllowed() }

        if (!isRunning) {
            isRunning = true
            appendLog("=== เริ่มระบบ NokaGrid Lite ===")
            onUpdateListener?.invoke()
            workerThread = thread(name = "NokaGridLoop") { runLoop() }
        }
        return START_STICKY
    }

    private fun runLoop() {
        enableFreeformSystem()
        val failCounts = mutableMapOf<String, Int>()
        val pendingScriptAt = mutableMapOf<String, Long>()
        var lastAfkMs = System.currentTimeMillis()
        var firstBootLaunchDone = false

        val disconnectRegex = Regex(
            "ErrorCode[=: ]*(266|267|277|278|279|292)|Connection lost|Disconnected from game|Failed to connect|Lost connection",
            RegexOption.IGNORE_CASE
        )
        val captchaActivityRegex = Regex(
            "WebView|Challenge|Captcha|Verification|Security|Arkose|Human",
            RegexOption.IGNORE_CASE
        )

        while (isRunning) {
            try {
                val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val pkgs = getPackages(this)
                val placeId = prefs.getString("place_id", "")?.trim().orEmpty()
                val privateLink = prefs.getString("private_link", "")?.trim().orEmpty()
                val checkSec = prefs.getInt("check_interval", 25).coerceAtLeast(10)
                val staggerSec = prefs.getInt("stagger_sec", 20).coerceAtLeast(8)
                val scriptWaitSec = prefs.getInt("script_wait_sec", 35).coerceAtLeast(10)
                val autoRunScript = prefs.getBoolean("auto_run_script", true)
                val afkSec = prefs.getInt("afk_interval", 600).coerceAtLeast(0)
                val minRamMb = prefs.getInt("min_ram_mb", 300).coerceAtLeast(0)
                val publicFallback = prefs.getBoolean("public_fallback", true)

                if (pkgs.isEmpty()) {
                    Thread.sleep(checkSec * 1000L)
                    continue
                }

                // 1. ตรวจสอบ RAM ว่าง
                if (minRamMb > 0) {
                    val freeRam = getFreeRamMb()
                    if (freeRam in 1 until minRamMb) {
                        appendLog("RAM ว่าง ${freeRam}MB (< ${minRamMb}MB) -> เคลียร์แคชพื้นหลัง")
                        runRoot("sync; echo 3 > /proc/sys/vm/drop_caches")
                    }
                }

                // 2. เช็กหน้าจอยืนยันตัวตน (Captcha / กดค้าง) และ Logcat
                val resumedDump = runRoot("dumpsys activity activities 2>/dev/null | grep -E 'ResumedActivity|topResumedActivity'")
                val recentLog = runRoot("logcat -d -t 140")
                val logLinesList = recentLog.lines()

                for ((index, pkg) in pkgs.withIndex()) {
                    if (!isRunning) break

                    // ถ้าจอนี้ถูกพักไว้เพราะติดหน้ายืนยันตัวตน ให้ข้ามไม่ไปสั่งรีสตาร์ท
                    if (pausedForVerify[pkg] == true) {
                        slotStates[pkg] = "รอคุณกดยืนยัน!"
                        continue
                    }

                    val pidRaw = runRoot("pidof $pkg").trim()
                    val pids = pidRaw.split(Regex("\\s+")).filter { it.isNotBlank() }

                    // ตรวจจับหน้ายืนยันความปลอดภัย (WebView / Captcha) ของแพ็กเกจนี้
                    val hitCaptchaActivity = resumedDump.lines().any {
                        it.contains(pkg) && captchaActivityRegex.containsMatchIn(it)
                    }
                    val hitCaptchaLog = pids.isNotEmpty() && logLinesList.any { line ->
                        pids.any { p -> line.contains(p) } &&
                            Regex("px-captcha|arkose|funcaptcha|challenge required|verify.*human", RegexOption.IGNORE_CASE)
                                .containsMatchIn(line)
                    }

                    if (hitCaptchaActivity || hitCaptchaLog) {
                        pausedForVerify[pkg] = true
                        pendingScriptAt.remove(pkg)
                        slotStates[pkg] = "ติดหน้ายืนยัน!"
                        appendLog("⚠️ [ช่อง ${index + 1}: $pkg] พบหน้ายืนยันความปลอดภัย -> พักรีจอยอัตโนมัติ")
                        sendDiscord(
                            this,
                            "⚠️ **NokaGrid Alert:** ช่อง #${index + 1} (`$pkg`) ติดหน้ายืนยันความปลอดภัย (กดค้าง) ระบบพักการรีจอยไว้ให้แล้ว กรุณาเข้า Redfinger เพื่อกดยืนยัน จากนั้นกด **Resume** ในปุ่มลอย `NG`"
                        )
                        continue
                    }

                    // หากแอพปิดตัวลง หรือหลุดเกม -> รีจอยเฉพาะจอนี้
                    val disconnected = pids.isNotEmpty() && logLinesList.any { line ->
                        disconnectRegex.containsMatchIn(line) &&
                            (pkgs.size == 1 || pids.any { p -> line.contains(p) })
                    }

                    if (pids.isEmpty() || disconnected) {
                        val reason = if (pids.isEmpty()) "แอพปิดตัว" else "Disconnect"
                        slotStates[pkg] = "กำลัง Rejoin..."
                        appendLog("[ช่อง ${index + 1}: $pkg] $reason -> เปิดใหม่และจัดเข้าช่อง")
                        relaunchAndTileSlot(pkg, index, pkgs.size, placeId, privateLink, publicFallback, failCounts)

                        if (autoRunScript) {
                            pendingScriptAt[pkg] = System.currentTimeMillis() + (scriptWaitSec * 1000L)
                        }

                        if (!firstBootLaunchDone && index < pkgs.lastIndex) {
                            // ทยอยเปิดทีละจอ เว้นระยะสุ่มเพื่อกันเด้งหน้ากดค้าง
                            val waitMs = (staggerSec + Random.nextInt(0, 6)) * 1000L
                            appendLog("หน่วงเวลา ${waitMs / 1000} วิ ก่อนเปิดจอถัดไป (กันหน้ายืนยัน)")
                            Thread.sleep(waitMs)
                        }
                        continue
                    }

                    // เช็กคิวกดรันสคริปต์หลังโหลดเกมเสร็จ
                    val runAt = pendingScriptAt[pkg]
                    if (runAt != null && System.currentTimeMillis() >= runAt) {
                        pendingScriptAt.remove(pkg)
                        slotStates[pkg] = "รันสคริปต์..."
                        tilePackageToSlot(this, pkg, index, pkgs.size)
                        Thread.sleep(500L)
                        runScriptTapSequence(this, pkg, index, pkgs.size)
                        sendDiscord(this, "✅ **NokaGrid:** ช่อง #${index + 1} (`$pkg`) รีจอยและกดรันสคริปต์เรียบร้อย")
                    }

                    failCounts[pkg] = 0
                    slotStates[pkg] = "Running"
                }

                firstBootLaunchDone = true
                val runningCnt = pkgs.count { slotStates[it] == "Running" }
                val verifyCnt = pkgs.count { pausedForVerify[it] == true }
                val statusSummary = if (verifyCnt > 0) {
                    "ปกติ $runningCnt/${pkgs.size} | รอยืนยัน $verifyCnt จอ"
                } else {
                    "กำลังเฝ้าดู $runningCnt/${pkgs.size} จอ (ปกติ)"
                }
                updateNotification(statusSummary)
                onUpdateListener?.invoke()
                mainHandler.post { if (isOverlayExpanded) renderOverlayContent() }

                // 3. Anti-AFK วนแตะจุดว่างทั้ง 4 ช่อง
                if (afkSec > 0 && System.currentTimeMillis() - lastAfkMs >= afkSec * 1000L) {
                    pkgs.forEachIndexed { idx, pkg ->
                        if (pausedForVerify[pkg] != true && slotStates[pkg] == "Running") {
                            val b = getSlotBounds(this, idx, pkgs.size)
                            // แตะแถวกลางค่อนบนของแต่ละหน้าต่าง (จุดว่างเลี่ยงปุ่มล่าง)
                            val (ax, ay) = b.pctToAbs(50 + Random.nextInt(-8, 9), 35 + Random.nextInt(-8, 9))
                            runRoot("input tap $ax $ay")
                            Thread.sleep(Random.nextLong(600L, 1200L))
                        }
                    }
                    appendLog("Anti-AFK: แตะกันหลุดครบทุกช่องที่กำลังรัน")
                    lastAfkMs = System.currentTimeMillis()
                }

                Thread.sleep(checkSec * 1000L)
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                appendLog("Error: ${e.message}")
                try {
                    Thread.sleep(5000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun relaunchAndTileSlot(
        pkg: String,
        index: Int,
        total: Int,
        placeId: String,
        privateLink: String,
        publicFallback: Boolean,
        failCounts: MutableMap<String, Int>
    ) {
        val fails = failCounts.getOrDefault(pkg, 0)
        val useVip = privateLink.isNotBlank() && (!publicFallback || fails < 3)
        val targetUri = when {
            useVip -> privateLink
            placeId.isNotBlank() -> "roblox://experiences/start?placeId=$placeId"
            else -> ""
        }

        runRoot("am force-stop $pkg")
        Thread.sleep(1500L)
        runRoot("logcat -c")

        val launchCmd = if (targetUri.isNotBlank()) {
            val safe = targetUri.replace("\"", "\\\"")
            "am start --windowingMode 5 -a android.intent.action.VIEW -p $pkg -d \"$safe\""
        } else {
            val resolved = runRoot("cmd package resolve-activity --brief $pkg | tail -n 1").trim()
            if (resolved.contains("/")) {
                "am start --windowingMode 5 -n $resolved"
            } else {
                "monkey -p $pkg -c android.intent.category.LAUNCHER 1"
            }
        }

        val out = runRoot(launchCmd)
        if (out.contains("Unknown option", true) || out.contains("Error", true)) {
            runRoot(launchCmd.replace("--windowingMode 5 ", ""))
        }

        failCounts[pkg] = fails + 1
        Thread.sleep(3500L)
        tilePackageToSlot(this, pkg, index, total)
        slotStates[pkg] = "กำลังโหลด..."
        onUpdateListener?.invoke()
    }

    // ==================== FLOATING PILL & % PICKER ====================

    private fun setupOverlayIfAllowed() {
        if (!Settings.canDrawOverlays(this)) {
            removeOverlay()
            return
        }
        if (overlayRoot != null) {
            renderOverlayContent()
            return
        }

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 12
            y = 140
        }

        overlayRoot = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        isOverlayExpanded = false
        renderOverlayContent()
        try {
            windowManager?.addView(overlayRoot, overlayParams)
        } catch (_: Exception) {
            overlayRoot = null
        }
    }

    private fun renderOverlayContent() {
        val root = overlayRoot ?: return
        root.removeAllViews()

        val pkgs = getPackages(this)
        val hasAlert = pkgs.any { pausedForVerify[it] == true }

        if (!isOverlayExpanded) {
            val pill = TextView(this).apply {
                text = if (hasAlert) "NG!" else "NG"
                setTextColor(Color.WHITE)
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = makeRounded(
                    Color.parseColor(if (hasAlert) "#DC2626" else "#CC1D7BF2"),
                    20f,
                    Color.WHITE
                )
                setPadding(dp(11), dp(9), dp(11), dp(9))
                setOnTouchListener(createDragTouchListener {
                    isOverlayExpanded = true
                    selectedSlotIdx = -1
                    renderOverlayContent()
                })
            }
            root.addView(pill)
            return
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeRounded(Color.parseColor("#EC141418"), 14f, Color.parseColor("#3F3F46"))
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setOnTouchListener(createDragTouchListener(null))
        }
        topBar.addView(TextView(this).apply {
            text = "NokaGrid Lite"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(4), 0, dp(12), 0)
        })
        topBar.addView(TextView(this).apply {
            text = " ✕ "
            setTextColor(Color.parseColor("#A1A1AA"))
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                isOverlayExpanded = false
                renderOverlayContent()
            }
        })
        panel.addView(topBar)

        // ปุ่มคำสั่งรวม
        val toolsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        toolsRow.addView(makeBtn("⊞ เรียง 4 จอ", "#1D7BF2") {
            isOverlayExpanded = false
            renderOverlayContent()
            thread { tileAllPackages(this@GridService) }
        })
        toolsRow.addView(makeBtn("▶ รันสคริปต์ทั้งหมด", "#16A34A") {
            isOverlayExpanded = false
            renderOverlayContent()
            thread {
                pkgs.forEachIndexed { idx, pkg ->
                    if (pausedForVerify[pkg] != true) {
                        runScriptTapSequence(this@GridService, pkg, idx, pkgs.size)
                    }
                }
            }
        })
        toolsRow.addView(makeBtn("🎯 หาพิกัด %", "#7C3AED") {
            isOverlayExpanded = false
            renderOverlayContent()
            showCoordinatePickerOverlay()
        })
        panel.addView(toolsRow)

        // รายการจอทั้ง 4 ช่อง
        pkgs.forEachIndexed { idx, pkg ->
            val st = slotStates[pkg] ?: "Idle"
            val isVerify = pausedForVerify[pkg] == true
            val rowBtn = TextView(this).apply {
                text = "ช่อง ${idx + 1}: $pkg  [$st]"
                setTextColor(Color.WHITE)
                textSize = 11f
                background = makeRounded(
                    Color.parseColor(if (isVerify) "#991B1B" else "#27272A"),
                    8f
                )
                setPadding(dp(10), dp(7), dp(10), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
                setOnClickListener {
                    selectedSlotIdx = if (selectedSlotIdx == idx) -1 else idx
                    renderOverlayContent()
                }
            }
            panel.addView(rowBtn)

            if (selectedSlotIdx == idx) {
                val subRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                }
                if (isVerify) {
                    subRow.addView(makeBtn("✓ ยืนยันแล้ว (Resume)", "#16A34A") {
                        pausedForVerify.remove(pkg)
                        slotStates[pkg] = "Running"
                        isOverlayExpanded = false
                        renderOverlayContent()
                        appendLog("[ช่อง ${idx + 1}: $pkg] ยืนยันตัวตนแล้ว -> กลับเข้าสู่โหมดเฝ้าดู")
                        thread {
                            tilePackageToSlot(this@GridService, pkg, idx, pkgs.size)
                            runScriptTapSequence(this@GridService, pkg, idx, pkgs.size)
                        }
                    })
                } else {
                    subRow.addView(makeBtn("▶ รันสคริปต์", "#16A34A") {
                        isOverlayExpanded = false
                        renderOverlayContent()
                        thread { runScriptTapSequence(this@GridService, pkg, idx, pkgs.size) }
                    })
                    subRow.addView(makeBtn("↻ Rejoin", "#D97706") {
                        isOverlayExpanded = false
                        renderOverlayContent()
                        thread { runRoot("am force-stop $pkg") }
                    })
                    subRow.addView(makeBtn("⏸ พักจอนี้", "#52525B") {
                        pausedForVerify[pkg] = true
                        slotStates[pkg] = "พักชั่วคราว"
                        renderOverlayContent()
                    })
                }
                panel.addView(subRow)
            }
        }

        // แถวล่าง: หน้าตั้งค่า / หยุดระบบ
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        bottomRow.addView(makeBtn("⚙ ตั้งค่า", "#3F3F46") {
            isOverlayExpanded = false
            renderOverlayContent()
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        })
        bottomRow.addView(makeBtn("■ หยุด Watchdog", "#DC2626") {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean("was_running", false).apply()
            stopSelf()
        })
        panel.addView(bottomRow)
        root.addView(panel)
    }

    private fun showCoordinatePickerOverlay() {
        val wm = windowManager ?: return
        removePickerOverlay()

        val pkgs = getPackages(this)
        val total = pkgs.size.coerceAtLeast(1)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )

        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#55000000"))
        }

        val banner = TextView(this).apply {
            text = "🎯 แตะตรงปุ่ม Noka ที่ต้องการให้กด (1 ครั้ง) เพื่ออ่านค่าพิกัด %"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            background = makeRounded(Color.parseColor("#DD18181B"), 12f, Color.parseColor("#3B82F6"))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(24) }
        }
        overlay.addView(banner)

        overlay.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                val rx = event.rawX.toInt()
                val ry = event.rawY.toInt()
                var pickedMsg = "ไม่ตรงช่องหน้าต่าง"
                var copyStr = ""

                for (i in 0 until total) {
                    val b = getSlotBounds(this, i, total)
                    if (rx in b.left..b.right && ry in b.top..b.bottom) {
                        val px = ((rx - b.left) * 100 / (b.right - b.left).coerceAtLeast(1)).coerceIn(1, 99)
                        val py = ((ry - b.top) * 100 / (b.bottom - b.top).coerceAtLeast(1)).coerceIn(1, 99)
                        copyStr = "$px,$py,2"
                        pickedMsg = "ช่อง #${i + 1} -> พิกัด: $copyStr (คัดลอกแล้ว!)"
                        break
                    }
                }
                removePickerOverlay()
                if (copyStr.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("noka_pct", copyStr))
                    appendLog("🎯 อ่านพิกัด %: $pickedMsg")
                }
                Toast.makeText(this, pickedMsg, Toast.LENGTH_LONG).show()
                true
            } else {
                false
            }
        }

        pickerOverlay = overlay
        try {
            wm.addView(overlay, lp)
        } catch (_: Exception) {
            pickerOverlay = null
        }
    }

    private fun removePickerOverlay() {
        val v = pickerOverlay ?: return
        try {
            windowManager?.removeView(v)
        } catch (_: Exception) {
        }
        pickerOverlay = null
    }

    private fun removeOverlay() {
        removePickerOverlay()
        val v = overlayRoot ?: return
        try {
            windowManager?.removeView(v)
        } catch (_: Exception) {
        }
        overlayRoot = null
    }

    private fun makeBtn(label: String, colorHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            background = makeRounded(Color.parseColor(colorHex), 8f)
            setPadding(dp(9), dp(7), dp(9), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(5) }
            setOnClickListener { onClick() }
        }
    }

    private fun createDragTouchListener(onTap: (() -> Unit)?): View.OnTouchListener {
        return object : View.OnTouchListener {
            private var startX = 0
            private var startY = 0
            private var touchX = 0f
            private var touchY = 0f
            private var moved = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                val lp = overlayParams ?: return false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = lp.x
                        startY = lp.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (abs(dx) > 10 || abs(dy) > 10) {
                            moved = true
                            lp.x = startX + dx
                            lp.y = startY + dy
                            try {
                                windowManager?.updateViewLayout(overlayRoot, lp)
                            } catch (_: Exception) {
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) onTap?.invoke()
                        return true
                    }
                }
                return false
            }
        }
    }

    private fun makeRounded(fill: Int, radiusDp: Float, stroke: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun startForegroundSafe(text: String) {
        val n = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "NokaGrid Lite", NotificationManager.IMPORTANCE_LOW)
        )
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("NokaGrid Lite")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NokaGridLite::CpuLock")
            wakeLock?.acquire()
        }
    }

    override fun onDestroy() {
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
        slotStates.clear()
        pausedForVerify.clear()
        mainHandler.post { removeOverlay() }
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        appendLog("=== หยุดระบบ NokaGrid Lite ===")
        onUpdateListener?.invoke()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
