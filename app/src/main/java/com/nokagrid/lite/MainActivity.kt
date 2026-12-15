package com.nokagrid.lite

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvRamInfo: TextView
    private lateinit var etPackages: EditText
    private lateinit var etPlaceId: EditText
    private lateinit var etPrivateLink: EditText
    private lateinit var etScriptSteps: EditText
    private lateinit var etScriptWait: EditText
    private lateinit var etStaggerSec: EditText
    private lateinit var etCheckSec: EditText
    private lateinit var etAfkSec: EditText
    private lateinit var etMinRam: EditText
    private lateinit var etDiscord: EditText

    private lateinit var swAutoScript: Switch
    private lateinit var swLandscapeGrid: Switch
    private lateinit var swPublicFallback: Switch
    private lateinit var swAutoBoot: Switch
    private lateinit var tvLogs: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        loadPrefs()
        refreshRam()
    }

    override fun onResume() {
        super.onResume()
        GridService.onUpdateListener = { runOnUiThread { refreshStatusAndLogs() } }
        refreshStatusAndLogs()
        refreshRam()
    }

    override fun onPause() {
        super.onPause()
        GridService.onUpdateListener = null
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0B0D"))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        scroll.addView(root)

        // Header Card
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#161619", 14f, "#26262B")
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        header.addView(TextView(this).apply {
            text = "NokaGrid Lite v1.0"
            setTextColor(Color.WHITE)
            textSize = 21f
            setTypeface(null, Typeface.BOLD)
        })
        tvStatus = TextView(this).apply {
            text = "สถานะ: หยุดทำงาน"
            setTextColor(Color.parseColor("#EF4444"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(2))
        }
        tvRamInfo = TextView(this).apply {
            text = "RAM --"
            setTextColor(Color.parseColor("#8E8E93"))
            textSize = 12f
        }
        header.addView(tvStatus)
        header.addView(tvRamInfo)
        root.addView(header)

        // ปุ่มควบคุมหลัก
        val btnRow1 = makeRow(8)
        btnRow1.addView(makeBtn("▶ เริ่มระบบ (Start)", "#16A34A", 1f) {
            savePrefs(wasRunning = true)
            requestNotifIfNeeded()
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "อนุญาต 'แสดงทับแอพอื่น' เพื่อใช้ปุ่มลอย NG", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
            startForegroundService(Intent(this, GridService::class.java))
            refreshStatusAndLogs()
        })
        btnRow1.addView(makeBtn("■ หยุด (Stop)", "#DC2626", 1f) {
            savePrefs(wasRunning = false)
            stopService(Intent(this, GridService::class.java))
            refreshStatusAndLogs()
        })
        root.addView(btnRow1)

        val btnRow2 = makeRow(12)
        btnRow2.addView(makeBtn("🔍 สแกน Noka ในเครื่อง", "#1D7BF2", 1f) { scanNokaPackages() })
        btnRow2.addView(makeBtn("⊞ จัดเรียง 4 จอตอนนี้", "#4F46E5", 1f) {
            savePrefs(wasRunning = GridService.isRunning)
            Toast.makeText(this, "กำลังจัดเรียงหน้าต่าง Freeform 2x2...", Toast.LENGTH_SHORT).show()
            thread { GridService.tileAllPackages(this) }
        })
        root.addView(btnRow2)

        // 1. แพ็กเกจและแมพ
        root.addView(sectionTitle("1. รายชื่อจอ Noka & แมพเป้าหมาย"))
        etPackages = addField(
            root,
            "Package Names (บรรทัดละ 1 จอ สูงสุด 4 จอ)",
            "free.noka0\nfree.noka1\nfree.noka2\nfree.noka3",
            multiline = true
        )
        etPlaceId = addField(root, "Place ID (แมพหลัก / สำรอง)", "2753915549", InputType.TYPE_CLASS_NUMBER)
        etPrivateLink = addField(root, "VIP / Private Server Link (ไม่ใส่ได้)", "", InputType.TYPE_TEXT_VARIATION_URI)

        // 2. กดรันสคริปต์อัตโนมัติหลังเข้าเกม
        root.addView(sectionTitle("2. กดรันสคริปต์อัตโนมัติ (พิกัด % ของแต่ละช่อง)"))
        swAutoScript = addSwitch(root, "กดรันสคริปต์อัตโนมัติหลัง Rejoin เข้าแมพ")
        etScriptSteps = addField(
            root,
            "ลำดับจุดแตะ (รูปแบบ: X%,Y%,รอวิ บรรทัดละ 1 จุด)\n* ใช้ปุ่ม '🎯 หาพิกัด %' ในปุ่มลอย NG เพื่อจิ้มดูค่าได้เลย *",
            "12,18,2\n75,68,2",
            multiline = true
        )
        val scriptRow = makeRow(10)
        etScriptWait = addHalfField(scriptRow, "รอโหลดแมพก่อนกด (วิ)", "35")
        etStaggerSec = addHalfField(scriptRow, "เว้นระยะเปิดทีละจอ (วิ)", "20")
        root.addView(scriptRow)

        // 3. Watchdog & Anti-AFK
        root.addView(sectionTitle("3. ตั้งค่า Watchdog & ประหยัด RAM"))
        val watchRow = makeRow(10)
        etCheckSec = addHalfField(watchRow, "เช็กหลุดทุก (วิ)", "25")
        etAfkSec = addHalfField(watchRow, "กัน AFK ทุก (วิ, 0=ปิด)", "600")
        root.addView(watchRow)

        etMinRam = addField(root, "เคลียร์แคชเมื่อ RAM ว่างต่ำกว่า (MB, 0=ปิด)", "300", InputType.TYPE_CLASS_NUMBER)
        swLandscapeGrid = addSwitch(root, "จัดเรียง 4 จอเป็นแนวนอน 2x2 (Landscape)")
        swPublicFallback = addSwitch(root, "สลับเข้า Public Place ID หากลิงก์ VIP เข้าไม่ได้ 3 ครั้ง")
        swAutoBoot = addSwitch(root, "เริ่มระบบอัตโนมัติเมื่อเครื่อง Redfinger รีบูต")

        // 4. Discord Webhook
        root.addView(sectionTitle("4. แจ้งเตือนเข้า Discord (เตือนเมื่อติดหน้ากดค้าง)"))
        etDiscord = addField(root, "Discord Webhook URL (ไม่ใส่ได้)", "https://discord.com/api/webhooks/...", InputType.TYPE_TEXT_VARIATION_URI)

        val utilRow = makeRow(12)
        utilRow.addView(makeBtn("เช็ก Root", "#3F3F46", 1f) {
            thread {
                val res = GridService.runRoot("id").trim()
                val ok = res.contains("uid=0")
                GridService.appendLog(if (ok) "Root OK: $res" else "ไม่พบ Root ($res)")
                runOnUiThread {
                    Toast.makeText(this, if (ok) "Root พร้อมใช้งาน!" else "ไม่พบสิทธิ์ Root", Toast.LENGTH_SHORT).show()
                }
            }
        })
        utilRow.addView(makeBtn("ทดสอบ Discord", "#5865F2", 1f) {
            savePrefs(wasRunning = GridService.isRunning)
            GridService.sendDiscord(this, "🔔 **NokaGrid Lite:** ทดสอบการเชื่อมต่อแจ้งเตือนสำเร็จ!")
            Toast.makeText(this, "ส่งข้อความทดสอบไป Discord แล้ว", Toast.LENGTH_SHORT).show()
        })
        utilRow.addView(makeBtn("บันทึกค่า", "#0284C7", 1f) {
            savePrefs(wasRunning = GridService.isRunning)
            Toast.makeText(this, "บันทึกการตั้งค่าเรียบร้อย", Toast.LENGTH_SHORT).show()
        })
        root.addView(utilRow)

        // Live Logs
        val logHeader = makeRow(4)
        logHeader.addView(TextView(this).apply {
            text = "บันทึกการทำงาน (Live Log)"
            setTextColor(Color.parseColor("#A1A1AA"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        logHeader.addView(TextView(this).apply {
            text = "ล้าง Log"
            setTextColor(Color.parseColor("#EF4444"))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { GridService.clearLogs() }
        })
        root.addView(logHeader)

        tvLogs = TextView(this).apply {
            text = "พร้อมทำงาน..."
            setTextColor(Color.parseColor("#4ADE80"))
            typeface = Typeface.MONOSPACE
            textSize = 11f
            background = roundedBg("#09090B", 10f, "#26262B")
            setPadding(dp(10), dp(10), dp(10), dp(10))
            minHeight = dp(180)
        }
        root.addView(tvLogs)

        setContentView(scroll)
    }

    private fun scanNokaPackages() {
        Toast.makeText(this, "กำลังสแกนหา Noka / Roblox...", Toast.LENGTH_SHORT).show()
        thread {
            val out = GridService.runRoot("pm list packages -3")
            val found = out.lines()
                .map { it.trim().removePrefix("package:") }
                .filter {
                    it.contains("noka", true) || it.contains("roblox", true) || it.contains("arceus", true)
                }
                .distinct()
                .sorted()
                .take(4)

            runOnUiThread {
                if (found.isEmpty()) {
                    Toast.makeText(this, "ไม่พบแพ็กเกจ Noka/Roblox (กรุณาเช็กสิทธิ์ Root)", Toast.LENGTH_LONG).show()
                } else {
                    etPackages.setText(found.joinToString("\n"))
                    savePrefs(wasRunning = GridService.isRunning)
                    AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                        .setTitle("พบทั้งหมด ${found.size} จอ")
                        .setMessage(found.joinToString("\n"))
                        .setPositiveButton("ตกลง", null)
                        .show()
                }
            }
        }
    }

    private fun refreshRam() {
        thread {
            val txt = GridService.getRamSummary()
            runOnUiThread { tvRamInfo.text = txt }
        }
    }

    private fun refreshStatusAndLogs() {
        if (GridService.isRunning) {
            val verifyCnt = GridService.pausedForVerify.size
            tvStatus.text = if (verifyCnt > 0) "สถานะ: กำลังทำงาน (⚠️ รอยืนยัน $verifyCnt จอ)" else "สถานะ: กำลังทำงาน (พื้นหลัง)"
            tvStatus.setTextColor(Color.parseColor(if (verifyCnt > 0) "#F59E0B" else "#22C55E"))
        } else {
            tvStatus.text = "สถานะ: หยุดทำงาน"
            tvStatus.setTextColor(Color.parseColor("#EF4444"))
        }
        tvLogs.text = GridService.getLogsText()
    }

    private fun loadPrefs() {
        val p = getSharedPreferences(GridService.PREFS_NAME, Context.MODE_PRIVATE)
        etPackages.setText(p.getString("packages", "free.noka0\nfree.noka1\nfree.noka2\nfree.noka3"))
        etPlaceId.setText(p.getString("place_id", ""))
        etPrivateLink.setText(p.getString("private_link", ""))
        etScriptSteps.setText(p.getString("script_steps", ""))
        etScriptWait.setText(p.getInt("script_wait_sec", 35).toString())
        etStaggerSec.setText(p.getInt("stagger_sec", 20).toString())
        etCheckSec.setText(p.getInt("check_interval", 25).toString())
        etAfkSec.setText(p.getInt("afk_interval", 600).toString())
        etMinRam.setText(p.getInt("min_ram_mb", 300).toString())
        etDiscord.setText(p.getString("discord_webhook", ""))
        swAutoScript.isChecked = p.getBoolean("auto_run_script", true)
        swLandscapeGrid.isChecked = p.getBoolean("landscape_grid", true)
        swPublicFallback.isChecked = p.getBoolean("public_fallback", true)
        swAutoBoot.isChecked = p.getBoolean("auto_boot", false)
    }

    private fun savePrefs(wasRunning: Boolean) {
        getSharedPreferences(GridService.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("packages", etPackages.text.toString().trim())
            .putString("place_id", etPlaceId.text.toString().trim())
            .putString("private_link", etPrivateLink.text.toString().trim())
            .putString("script_steps", etScriptSteps.text.toString().trim())
            .putInt("script_wait_sec", etScriptWait.text.toString().toIntOrNull()?.coerceAtLeast(10) ?: 35)
            .putInt("stagger_sec", etStaggerSec.text.toString().toIntOrNull()?.coerceAtLeast(8) ?: 20)
            .putInt("check_interval", etCheckSec.text.toString().toIntOrNull()?.coerceAtLeast(10) ?: 25)
            .putInt("afk_interval", etAfkSec.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 600)
            .putInt("min_ram_mb", etMinRam.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 300)
            .putString("discord_webhook", etDiscord.text.toString().trim())
            .putBoolean("auto_run_script", swAutoScript.isChecked)
            .putBoolean("landscape_grid", swLandscapeGrid.isChecked)
            .putBoolean("public_fallback", swPublicFallback.isChecked)
            .putBoolean("auto_boot", swAutoBoot.isChecked)
            .putBoolean("was_running", wasRunning)
            .apply()
    }

    private fun sectionTitle(title: String): TextView {
        return TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(6))
        }
    }

    private fun addField(
        parent: LinearLayout,
        label: String,
        hintText: String,
        inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT,
        multiline: Boolean = false
    ): EditText {
        parent.addView(TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#A1A1AA"))
            textSize = 11f
        })
        val et = EditText(this).apply {
            hint = hintText
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#52525B"))
            inputType = if (multiline) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE else inputTypeFlags
            background = roundedBg("#1E1E24", 9f, "#2E2E36")
            setPadding(dp(10), dp(9), dp(10), dp(9))
            textSize = 13f
            if (multiline) minLines = 3
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(10)
            }
        }
        parent.addView(et)
        return et
    }

    private fun addHalfField(row: LinearLayout, label: String, hintText: String): EditText {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val et = addField(col, label, hintText, InputType.TYPE_CLASS_NUMBER)
        row.addView(col)
        return et
    }

    private fun addSwitch(parent: LinearLayout, label: String): Switch {
        val sw = Switch(this).apply {
            text = label
            setTextColor(Color.parseColor("#E4E4E7"))
            textSize = 13f
            setPadding(0, dp(4), 0, dp(8))
        }
        parent.addView(sw)
        return sw
    }

    private fun makeRow(bottomMarginDp: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(bottomMarginDp) }
        }
    }

    private fun makeBtn(label: String, colorHex: String, weight: Float, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = roundedBg(colorHex, 10f)
            setPadding(dp(8), dp(11), dp(8), dp(11))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun roundedBg(fillHex: String, radiusDp: Float, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun requestNotifIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
            }
        }
    }
}
