package com.farmblock.bot

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.farmblock.bot.service.BotAccessibilityService
import com.farmblock.bot.service.OverlayService
import com.farmblock.bot.solver.BoardState
import com.farmblock.bot.solver.PuzzleSolver
import com.farmblock.bot.solver.SampleLevels
import com.farmblock.bot.vision.BoardDetector
import com.farmblock.bot.vision.DebugRenderer
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var settings: BotSettings
    private lateinit var overlayStatus: TextView
    private lateinit var accessibilityStatus: TextView
    private lateinit var resultText: TextView
    private lateinit var previewImage: ImageView
    private lateinit var progress: LinearProgressIndicator

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) analyzeScreenshot(uri)
    }

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settings = BotSettings(this)

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, bottom = bars.bottom, left = bars.left, right = bars.right)
            insets
        }

        overlayStatus = findViewById(R.id.overlayStatus)
        accessibilityStatus = findViewById(R.id.accessibilityStatus)
        resultText = findViewById(R.id.resultText)
        previewImage = findViewById(R.id.previewImage)
        progress = findViewById(R.id.progress)

        findViewById<MaterialButton>(R.id.overlayButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
        }
        findViewById<MaterialButton>(R.id.accessibilityButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<MaterialButton>(R.id.pickButton).setOnClickListener { pickImage.launch("image/*") }
        findViewById<MaterialButton>(R.id.sampleButton).setOnClickListener { solveSample() }
        findViewById<MaterialButton>(R.id.startButton).setOnClickListener { startBot() }
        findViewById<MaterialButton>(R.id.stopButton).setOnClickListener { OverlayService.stop(this) }

        setupSettings()

        if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    // ------------------------------------------------------------------ permissions

    @SuppressLint("SetTextI18n")
    private fun refreshPermissionStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        val a11yOk = isAccessibilityEnabled()
        overlayStatus.text = (if (overlayOk) "✅ " else "❌ ") + getString(R.string.overlay_permission)
        accessibilityStatus.text = (if (a11yOk) "✅ " else "❌ ") + getString(R.string.accessibility_permission)
        findViewById<MaterialButton>(R.id.overlayButton).isEnabled = !overlayOk
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (BotAccessibilityService.isRunning) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(this, BotAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun startBot() {
        if (!Settings.canDrawOverlays(this)) {
            toast("Cần quyền hiển thị trên ứng dụng khác / Overlay permission required")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
            return
        }
        if (!isAccessibilityEnabled()) {
            toast("Hãy bật dịch vụ trợ năng Farm Block Bot / Enable the Farm Block Bot accessibility service")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        OverlayService.start(this)
        toast("Bot đã bật – mở game Farm Block / Bot started – open Farm Block")
        moveTaskToBack(true)
    }

    // ------------------------------------------------------------------ settings

    @SuppressLint("SetTextI18n")
    private fun setupSettings() {
        val chips = findViewById<ChipGroup>(R.id.gridChips)
        val current = settings.gridSpec.toString()
        for (opt in BotSettings.GRID_OPTIONS) {
            val chip = Chip(this).apply {
                text = opt
                isCheckable = true
                isChecked = opt.equals(current, ignoreCase = true)
                id = View.generateViewId()
            }
            chips.addView(chip)
        }
        chips.setOnCheckedStateChangeListener { group, ids ->
            val chip = ids.firstOrNull()?.let { group.findViewById<Chip>(it) } ?: return@setOnCheckedStateChangeListener
            settings.gridSpec = com.farmblock.bot.vision.GridSpec.parse(chip.text.toString())
        }

        val dragLabel = findViewById<TextView>(R.id.dragLabel)
        val delayLabel = findViewById<TextView>(R.id.delayLabel)
        val dragSlider = findViewById<Slider>(R.id.dragSlider)
        val delaySlider = findViewById<Slider>(R.id.delaySlider)
        dragSlider.value = settings.dragDurationMs.coerceIn(100, 1500).toFloat().let { (it / 50).toInt() * 50f }
        delaySlider.value = settings.stepDelayMs.coerceIn(100, 3000).toFloat().let { (it / 50).toInt() * 50f }
        dragLabel.text = "${getString(R.string.drag_duration)}: ${dragSlider.value.toInt()} ms"
        delayLabel.text = "${getString(R.string.step_delay)}: ${delaySlider.value.toInt()} ms"
        dragSlider.addOnChangeListener { _, v, _ ->
            settings.dragDurationMs = v.toLong()
            dragLabel.text = "${getString(R.string.drag_duration)}: ${v.toInt()} ms"
        }
        delaySlider.addOnChangeListener { _, v, _ ->
            settings.stepDelayMs = v.toLong()
            delayLabel.text = "${getString(R.string.step_delay)}: ${v.toInt()} ms"
        }
    }

    // ------------------------------------------------------------------ test on screenshot

    private fun analyzeScreenshot(uri: Uri) {
        progress.visibility = View.VISIBLE
        resultText.text = "…"
        lifecycleScope.launch {
            val out = withContext(Dispatchers.Default) {
                runCatching {
                    val src = ImageDecoder.createSource(contentResolver, uri)
                    val bmp = ImageDecoder.decodeBitmap(src) { d, _, _ ->
                        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        d.isMutableRequired = true
                    }
                    val detected = BoardDetector().detect(bmp, settings.gridSpec)
                    if (detected == null) {
                        Triple(bmp, "❌ Không tìm thấy bàn chơi / Board not found", null)
                    } else {
                        val res = PuzzleSolver().solve(detected.boardState)
                        val canvas = Canvas(bmp)
                        DebugRenderer.draw(canvas, detected, detected.boardState, res.moves.firstOrNull())
                        val sb = StringBuilder()
                        sb.appendLine("Grid ${detected.boardState.cols}x${detected.boardState.rows}  " +
                            "cell ${detected.cellWidth.toInt()}x${detected.cellHeight.toInt()} px  " +
                            "confidence ${(detected.confidence * 100).toInt()}%")
                        detected.warnings.forEach { sb.appendLine("⚠ $it") }
                        sb.append(describe(detected.boardState, res))
                        Triple(bmp, sb.toString(), detected)
                    }
                }
            }
            progress.visibility = View.GONE
            out.onSuccess { (bmp, text, _) ->
                showPreview(bmp)
                resultText.text = text
            }.onFailure { resultText.text = "❌ ${it.message}" }
        }
    }

    private fun solveSample() {
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val board = SampleLevels.level9()
            val res = withContext(Dispatchers.Default) { PuzzleSolver().solve(board) }
            progress.visibility = View.GONE
            previewImage.visibility = View.GONE
            resultText.text = "Sample: Level 9 (docs/reference_level9.jpg)\n" + describe(board, res)
        }
    }

    private fun describe(board: BoardState, res: PuzzleSolver.Result): String {
        val sb = StringBuilder()
        sb.appendLine(board.toAscii())
        sb.appendLine("Gates: " + board.gates.joinToString { "${it.edge.name.first()}${it.startIdx}-${it.endExclusive - 1}:${it.color.label}" })
        sb.appendLine()
        if (res.solved) {
            sb.appendLine("✅ ${res.moves.size} moves · ${res.statesExplored} states · ${res.timeMs} ms · ${res.message}")
            res.moves.forEachIndexed { i, m -> sb.appendLine("${(i + 1).toString().padStart(3)}. $m") }
        } else {
            sb.appendLine("❌ ${res.message}")
        }
        return sb.toString()
    }

    private fun showPreview(bmp: Bitmap) {
        previewImage.setImageBitmap(bmp)
        previewImage.visibility = View.VISIBLE
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
