package com.noyclic.literdsp

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ProbeActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NextVRera-QNN-DSP").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)
    private lateinit var journal: ProbeJournal
    private lateinit var status: TextView
    private lateinit var install: Button
    private lateinit var probe: Button
    @Volatile private var modelsReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        journal = ProbeJournal(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 18, 18, 18)
            setBackgroundColor(Color.BLACK)
        }
        root.addView(TextView(this).apply {
            text = "NEXTVRERA · QUALCOMM QNN DSP PROBE"
            textSize = 18f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.MONOSPACE
        })
        root.addView(TextView(this).apply {
            text = "Изолированный тест двух Qualcomm hand-моделей. Камера не используется; MediaPipe и основное приложение не затрагиваются."
            textSize = 13f
            setTextColor(0xffb8c5d0.toInt())
            setPadding(0, 8, 0, 12)
        })
        install = Button(this).apply {
            text = "СКАЧАТЬ МОДЕЛИ · ~15 МБ"
            setOnClickListener { downloadModels() }
        }
        root.addView(install)
        probe = Button(this).apply {
            text = "ЗАПУСТИТЬ СТРОГИЙ QNN DSP ТЕСТ"
            isEnabled = false
            setOnClickListener { runProbe() }
        }
        root.addView(probe)
        root.addView(Button(this).apply {
            text = "КОПИРОВАТЬ ПОЛНЫЙ ОТЧЁТ"
            setOnClickListener {
                val report = journal.snapshot()
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("NextVRera QNN DSP report", report))
                status.text = "$report\n\nОтчёт скопирован."
            }
        })
        val scroll = ScrollView(this)
        status = TextView(this).apply {
            text = journal.snapshot()
            textSize = 13f
            setTextColor(0xffe0e8ef.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(12, 16, 12, 16)
            setBackgroundColor(0xff101820.toInt())
        }
        scroll.addView(status)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        refresh()
    }

    private fun refresh() {
        worker.execute {
            val ready = runCatching { ModelStore.installed(this) != null }.getOrDefault(false)
            modelsReady = ready
            runOnUiThread {
                if (!isFinishing) {
                    probe.isEnabled = ready && !busy.get()
                    if (ready) status.text = "Обе модели установлены и SHA-256 проверены. Можно запускать DSP тест."
                }
            }
        }
    }

    private fun downloadModels() {
        executeExclusive("DOWNLOAD_START", "Загрузка закреплённых Qualcomm моделей…") {
            journal.stage("MODEL_DOWNLOAD_BEGIN", "revision=${ModelStore.REVISION}")
            val pair = ModelStore.download(this) { name, done, total ->
                updateStatus("$name: ${if (total > 0) done * 100 / total else 0}% ($done / $total bytes)")
            }
            modelsReady = true
            journal.stage("MODEL_DOWNLOAD_COMPLETE")
            journal.info("detector", "${pair.detector.name} bytes=${pair.detector.length()}")
            journal.info("landmark", "${pair.landmark.name} bytes=${pair.landmark.length()}")
            updateStatus(journal.snapshot() + "\nМодели проверены. Можно запускать DSP тест.")
        }
    }

    private fun runProbe() {
        executeExclusive("DSP_RUN_START", "Подготовка строгого QNN DSP теста…") {
            journal.begin()
            journal.stage("MODEL_STORE_VERIFY")
            val pair = checkNotNull(ModelStore.installed(this)) {
                "Model files are missing or SHA-256 verification failed."
            }
            val modelResults = listOf(
                "PALM DETECTOR" to pair.detector,
                "HAND LANDMARK" to pair.landmark
            )
            for ((label, model) in modelResults) {
                journal.stage("MODEL_BEGIN", "$label · ${model.name}")
                updateStatus(journal.snapshot())
                DspModelProbe(this, model, journal).use { it.run() }
            }
            journal.stage("RUN_COMPLETE", "Both model invocations returned")
            journal.info("result", "PASS means invocation completed; DSP operator placement remains NOT_VERIFIED")
            updateStatus(journal.snapshot() + "\n\nТест завершён. Operator placement: NOT_VERIFIED.")
        }
    }

    /**
     * All worker operations share one guarded lifecycle. Catchable failures are journaled;
     * native fatal signals still terminate the process, leaving the last durable breadcrumb.
     */
    private fun executeExclusive(stage: String, initialStatus: String, operation: () -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        setBusy(true)
        updateStatus(initialStatus)
        worker.execute {
            var activeStage = stage
            try {
                journal.stage(activeStage)
                operation()
            } catch (error: Throwable) {
                journal.failure(activeStage, error)
                updateStatus(journal.snapshot() + "\n\nFAILED: ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                busy.set(false)
                runOnUiThread {
                    if (!isFinishing) {
                        install.isEnabled = true
                        probe.isEnabled = modelsReady
                        status.text = journal.snapshot()
                    }
                }
            }
        }
    }

    private fun updateStatus(value: String) {
        runOnUiThread { if (!isFinishing) status.text = value }
    }

    private fun setBusy(value: Boolean) {
        runOnUiThread {
            if (!isFinishing) {
                install.isEnabled = !value
                probe.isEnabled = !value && modelsReady
            }
        }
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}
