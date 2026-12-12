package com.noyclic.literdsp

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Standalone DSP diagnostic UI. The CPU reference control is deliberately a separate button and
 * separate runner; it is never selected by a failed strict DSP test.
 */
class ProbeActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NextVRera-QNN-DSP").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)
    private lateinit var journal: ProbeJournal
    private lateinit var crashLog: CrashLogStore
    private lateinit var status: TextView
    private lateinit var install: Button
    private lateinit var probe: Button
    private lateinit var reference: Button
    private lateinit var export: Button
    private lateinit var importRtmpose: Button
    private lateinit var removeRtmpose: Button
    private lateinit var compareRtmpose: Button
    private lateinit var rtmposeSelectionLabel: TextView
    private lateinit var probeRtmposeDsp: Button
    private lateinit var probeRtmposeCpu: Button
    private val rtmposeStore by lazy {
        ImportedRtmposeModelStore(File(noBackupFilesDir, "imported-rtmpose-int8"))
    }
    @Volatile private var modelsReady = false
    @Volatile private var rtmposeReady = false
    @Volatile private var rtmposeHasSelection = false
    @Volatile private var rtmposeSelectionStatus = "Проверяю сохранённую модель…"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        journal = ProbeJournal(this)
        crashLog = CrashLogStore(this)
        crashLog.installUncaughtExceptionHandler(journal)
        buildUi()
        recoverPreviousProcessExit()
        refreshModels()
        refreshImportedRtmpose()
    }

    private fun buildUi() {
        // A single vertical page keeps every action reachable on phone-sized screens.
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 24)
            setBackgroundColor(Color.BLACK)
        }
        page.addView(TextView(this).apply {
            text = "NEXTVRERA · QUALCOMM QNN DSP PROBE"
            textSize = 18f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.MONOSPACE
        })
        page.addView(TextView(this).apply {
            text = "MobileNet INT8 control + две Qualcomm hand-модели. Камера не используется; MediaPipe и основное приложение не затрагиваются."
            textSize = 13f
            setTextColor(0xffb8c5d0.toInt())
            setPadding(0, 8, 0, 8)
        })
        page.addView(TextView(this).apply {
            text = "ВАЖНО: CPU reference — отдельный диагностический контроль без delegate. Это НЕ fallback и он не запускается автоматически при ошибке DSP."
            textSize = 12f
            setTextColor(0xffffcc80.toInt())
            setPadding(0, 0, 0, 10)
        })
        install = Button(this).apply {
            text = "СКАЧАТЬ МОДЕЛИ · ~20 МБ"
            setOnClickListener { downloadModels() }
        }
        page.addView(install)
        probe = Button(this).apply {
            text = "ЗАПУСТИТЬ СТРОГИЙ QNN DSP ТЕСТ"
            isEnabled = false
            setOnClickListener { runProbe() }
        }
        page.addView(probe)
        reference = Button(this).apply {
            text = "CPU REFERENCE CONTROL · БЕЗ DELEGATE"
            isEnabled = false
            setOnClickListener { runReferenceControl() }
        }
        page.addView(reference)
        page.addView(TextView(this).apply {
            text = "RTMPose-M Hand INT8: выбери свой .tflite. Синтетический тест модели, без камеры. CPU и DSP запускаются отдельно."
            textSize = 13f
            setTextColor(0xffb8c5d0.toInt())
            setPadding(0, 12, 0, 4)
        })
        importRtmpose = Button(this).apply {
            text = "ВЫБРАТЬ RTMPOSE INT8 .TFLITE"
            setOnClickListener { requestRtmposeImport() }
        }
        page.addView(importRtmpose)
        rtmposeSelectionLabel = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        page.addView(rtmposeSelectionLabel)
        removeRtmpose = Button(this).apply {
            text = "УДАЛИТЬ КОПИЮ ИЗ ПРОБНИКА"
            setOnClickListener { confirmRtmposeRemoval() }
        }
        page.addView(removeRtmpose)
        compareRtmpose = Button(this).apply {
            text = "СРАВНИТЬ CPU И QNN DSP"
            setOnClickListener { compareImportedRtmpose() }
        }
        page.addView(compareRtmpose)
        probeRtmposeDsp = Button(this).apply {
            text = "RTMPOSE INT8 · QNN DSP"
            setOnClickListener { runImportedRtmpose(useDsp = true) }
        }
        page.addView(probeRtmposeDsp)
        probeRtmposeCpu = Button(this).apply {
            text = "RTMPOSE INT8 · CPU ЭТАЛОН"
            setOnClickListener { runImportedRtmpose(useDsp = false) }
        }
        page.addView(probeRtmposeCpu)
        page.addView(Button(this).apply {
            text = "ПОСЛЕДНИЕ ЛОГИ КРАША · ПОКАЗАТЬ"
            setOnClickListener { showCrashLog() }
        })
        page.addView(Button(this).apply {
            text = "КОПИРОВАТЬ ЛОГИ КРАША"
            setOnClickListener { copyCrashLog() }
        })
        page.addView(Button(this).apply {
            text = "КОПИРОВАТЬ ПОЛНЫЙ ОТЧЁТ"
            setOnClickListener { copyReport() }
        })
        export = Button(this).apply {
            text = "ЭКСПОРТИРОВАТЬ ZIP-ДИАГНОСТИКУ"
            setOnClickListener { requestBundleExport() }
        }
        page.addView(export)

        status = TextView(this).apply {
            text = journal.snapshot()
            textSize = 12f
            setTextColor(0xffe0e8ef.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(12, 16, 12, 16)
            setBackgroundColor(0xff101820.toInt())
            setTextIsSelectable(true)
        }
        page.addView(status, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.BLACK)
            addView(page, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        setContentView(scroll)
        updateButtons()
    }

    private fun recoverPreviousProcessExit() {
        status.text = journal.snapshot() + "\n\nПроверка истории предыдущего завершения процесса…"
        worker.execute {
            val records = ApplicationExitHistory.collect(this, journal)
            records.forEach(crashLog::recordProcessExit)
            val descriptor = DeviceDescriptorFactory.from(
                nativeLibraryDir = applicationInfo.nativeLibraryDir.orEmpty(),
                dataDirectory = applicationInfo.dataDir.orEmpty()
            )
            val inventory = NativeLibraryInventory.capture(this)
            journal.appendBlock(
                "STARTUP_ENVIRONMENT",
                ProbeResultFormatter.formatEnvironment(descriptor, inventory)
            )
            val message = if (records.isEmpty()) {
                "Новых записей ApplicationExitInfo не найдено."
            } else {
                "Импортировано записей о завершении процесса: ${records.size}. Native tombstone сохранён отдельно, если Android его предоставил."
            }
            journal.info("startup.recovery", message)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) status.text = journal.snapshot() + "\n\n" + message
            }
        }
    }

    private fun refreshModels() {
        worker.execute {
            val ready = runCatching { ModelStore.installed(this) != null }.getOrDefault(false)
            modelsReady = ready
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    updateButtons()
                    if (ready) status.text = journal.snapshot() + "\n\nВсе 3 модели установлены и проверены (2 SHA-256 + 1 Git blob SHA-1)."
                }
            }
        }
    }

    private fun downloadModels() {
        executeExclusive("DOWNLOAD_START", "Загрузка закреплённых Qualcomm моделей…") {
            journal.stage(
                "MODEL_DOWNLOAD_BEGIN",
                "handModelRevision=${ModelStore.REVISION}; mobileNetGitRevision=${ModelStore.MOBILENET_REVISION}"
            )
            val pair = ModelStore.download(this) { name, done, total ->
                updateStatus("$name: ${if (total > 0) done * 100 / total else 0}% ($done / $total bytes)")
            }
            modelsReady = true
            journal.stage("MODEL_DOWNLOAD_COMPLETE")
            journal.info("detector", "${pair.detector.name} bytes=${pair.detector.length()}")
            journal.info("landmark", "${pair.landmark.name} bytes=${pair.landmark.length()}")
            journal.info(
                "mobileNetControl",
                "${pair.mobileNetControl.name} bytes=${pair.mobileNetControl.length()} gitBlobSha1=${ModelStore.MOBILENET_GIT_BLOB_SHA1}"
            )
            updateStatus(journal.snapshot() + "\nВсе модели проверены. Сначала строгий DSP-тест выполнит известный INT8 контроль.")
        }
    }

    private fun runProbe() {
        executeExclusive("DSP_RUN_START", "Подготовка строгого QNN DSP теста…") {
            journal.begin()
            journal.stage("DSP_RUN_START", "backend=QNN DSP_BACKEND; NNAPI=false; XNNPACK=false")
            val pair = checkNotNull(ModelStore.installed(this)) {
                "Model files are missing or SHA-256 verification failed."
            }
            journal.stage(
                "MOBILENET_INT8_DSP_CONTROL_BEGIN",
                "${pair.mobileNetControl.name}; 100 iterations; pinned legacy hardware-probe model"
            )
            updateStatus(journal.snapshot())
            val controlResult = DspModelProbe(this, pair.mobileNetControl, journal).use {
                it.run(iterations = DiagnosticLimits.MAX_ITERATIONS)
            }
            journal.info("mobilenet.control.verdict", controlResult.verdict.name)
            journal.info("mobilenet.control.backendEvidence", controlResult.backendEvidence.name)
            journal.info("mobilenet.control.detail", controlResult.detail)
            check(controlResult.backendEvidence == BackendEvidence.INVOCATION_COMPLETED) {
                "Known-good MobileNet control did not complete a QNN DSP invocation."
            }

            val handModels = listOf(
                "PALM DETECTOR" to pair.detector,
                "HAND LANDMARK" to pair.landmark
            )
            val expectedPreflightMessage =
                "not compatible with QNN DSP_BACKEND's quantized INT8/UINT8 I/O contract"
            for ((label, model) in handModels) {
                journal.stage("HAND_MODEL_PREFLIGHT_BEGIN", "$label · ${model.name}")
                updateStatus(journal.snapshot())
                val outcome = runCatching { DspModelProbe(this, model, journal).use { it.run() } }
                val error = outcome.exceptionOrNull() ?: continue
                val isExpectedFloatModelRejection = generateSequence(error) { it.cause }
                    .any { it.message?.contains(expectedPreflightMessage) == true }
                if (!isExpectedFloatModelRejection) throw error
                journal.info(
                    "handModel.${label.lowercase().replace(' ', '_')}.result",
                    "REJECTED before QNN delegate creation: current pinned hand model is FLOAT32"
                )
            }
            journal.stage(
                "RUN_COMPLETE",
                "Known-good MobileNet INT8 DSP control invoked; hand-model tensor contracts recorded"
            )
            journal.info(
                "result",
                "MobileNet QNN DSP invocation completed. Current hand models remain FLOAT32 and are rejected before delegate creation; no hand-tracking inference is claimed."
            )
            updateStatus(
                journal.snapshot() +
                    "\n\nMobileNet DSP control завершён. Hand-модели пока FLOAT32 и отклонены до QNN; трекинг ещё не запускался."
            )
        }
    }

    private fun runReferenceControl() {
        executeExclusive("REFERENCE_RUN_START", "Запуск отдельного CPU reference control…") {
            journal.begin()
            journal.stage("REFERENCE_RUN_START", "explicit user choice; no QNN delegate; no fallback")
            val pair = checkNotNull(ModelStore.installed(this)) {
                "Model files are missing or SHA-256 verification failed."
            }
            for ((label, model) in listOf(
                "MOBILENET V1 INT8 CONTROL" to pair.mobileNetControl,
                "PALM DETECTOR" to pair.detector,
                "HAND LANDMARK" to pair.landmark
            )) {
                journal.stage("REFERENCE_MODEL_BEGIN", "$label · ${model.name}")
                updateStatus(journal.snapshot())
                ReferenceInterpreterProbe(this, model, journal).run()
            }
            journal.stage("REFERENCE_RUN_COMPLETE", "reference control complete; this does not prove DSP support")
            journal.info("result", "CPU_REFERENCE_CONTROL only; do not compare this as a DSP pass")
            updateStatus(journal.snapshot() + "\n\nCPU reference завершён отдельно. Это НЕ результат DSP и НЕ fallback.")
        }
    }

    /**
     * All UI-launched operations share one guarded lifecycle. Catchable failures are journaled;
     * native fatal signals still terminate the process, leaving the last durable breadcrumb.
     */
    private fun executeExclusive(stage: String, initialStatus: String, operation: () -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        setBusy(true)
        updateStatus(initialStatus)
        worker.execute {
            try {
                journal.stage(stage)
                operation()
            } catch (error: Throwable) {
                journal.failure(stage, error)
                updateStatus(journal.snapshot() + "\n\nFAILED: ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                busy.set(false)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        updateButtons()
                        status.text = journal.snapshot()
                    }
                }
            }
        }
    }

    private fun showCrashLog() {
        status.text = crashLog.snapshot()
    }

    private fun copyCrashLog() {
        val report = crashLog.snapshot()
        runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("NextVRera crash log", report))
            status.text = "$report\n\nЛог краша скопирован."
        }.onFailure {
            status.text = "$report\n\nНе удалось скопировать лог краша: ${it.message}"
        }
    }

    private fun copyReport() {
        val report = journal.snapshot()
        runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("NextVRera QNN DSP report", report))
            status.text = "$report\n\nОтчёт скопирован."
        }.onFailure {
            status.text = "$report\n\nНе удалось скопировать отчёт: ${it.message}"
        }
    }

    private fun refreshImportedRtmpose() {
        worker.execute {
            refreshRtmposeSelectionState()
            runOnUiThread { if (!isFinishing && !isDestroyed) updateButtons() }
        }
    }

    private fun refreshRtmposeSelectionState() {
        rtmposeHasSelection = rtmposeStore.hasSelection()
        try {
            val model = rtmposeStore.verifiedSelection()
            if (model == null) {
                rtmposeReady = false
                rtmposeSelectionStatus = "Модель RTMPose не выбрана."
                return
            }
            showVerifiedRtmposeSelection(model)
        } catch (error: Exception) {
            rtmposeReady = false
            rtmposeSelectionStatus = "Выбранная копия не прошла проверку. Замени или удали её."
            journal.info("rtmpose.selection", error.message ?: "Verification failed.")
        }
    }

    private fun showVerifiedRtmposeSelection(model: ImportedRtmposeModel) {
        rtmposeHasSelection = true
        rtmposeReady = true
        rtmposeSelectionStatus = "Выбрана модель RTMPose · SHA-256 ${model.sha256.take(12)}…\n" +
            "Целостность файла проверена. Тензоры проверяются перед запуском."
    }

    private fun confirmRtmposeRemoval() {
        AlertDialog.Builder(this)
            .setTitle("Удалить копию модели из пробника?")
            .setMessage("Исходный .tflite в твоих файлах и встроенные модели не изменятся.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                executeExclusive("RTMPOSE_REMOVE", "Удаляю импортированную копию…") {
                    try {
                        rtmposeStore.clearSelection()
                        journal.info("rtmpose.remove", "Local imported selection cleared.")
                    } finally {
                        refreshRtmposeSelectionState()
                    }
                }
            }
            .show()
    }

    private fun compareImportedRtmpose() {
        executeExclusive("RTMPOSE_COMPARE", "Проверяю одну модель на CPU и DSP…") {
            journal.begin()
            val model = currentRtmposeModel()
            val cpu = try {
                ReferenceInterpreterProbe(this, model.file, journal, expectedRtmposeSha256 = model.sha256).use { it.run() }
            } catch (error: Exception) {
                journal.failure("RTMPOSE_COMPARE_CPU", error)
                null
            }
            // Store CPU evidence before entering the native DSP path. A fatal
            // vendor crash cannot return, but this phase remains in the journal.
            journal.appendBlock("RTMPOSE_COMPARISON_CPU_BASELINE",
                rtmposeComparisonReport(model.sha256, cpu, null))
            if (cpu?.verdict != ProbeVerdict.PASS || cpu.latency == null || cpu.rtmposeIdentity == null) {
                journal.info("rtmpose.compare",
                    "Сравнение остановлено: CPU не завершил проверку. DSP не запускался. Проверь .tflite и тензоры.")
                journal.appendBlock("RTMPOSE_COMPARISON", rtmposeComparisonReport(model.sha256, cpu, null))
                return@executeExclusive
            }
            val dsp = try {
                DspModelProbe(this, model.file, journal, expectedRtmposeSha256 = model.sha256).use { it.run() }
            } catch (error: Exception) {
                journal.failure("RTMPOSE_COMPARE_DSP", error)
                null
            }
            journal.appendBlock("RTMPOSE_COMPARISON",
                rtmposeComparisonReport(model.sha256, cpu, dsp))
        }
    }

    private fun currentRtmposeModel(): ImportedRtmposeModel = try {
        checkNotNull(rtmposeStore.verifiedSelection()) { "Сначала выбери RTMPose INT8 .tflite." }
            .also(::showVerifiedRtmposeSelection)
    } catch (error: Exception) {
        refreshRtmposeSelectionState()
        throw error
    }

    private fun requestRtmposeImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // Providers often use application/octet-stream or a generic MIME type for .tflite.
            type = "*/*"
        }
        runCatching { startActivityForResult(intent, REQUEST_RTMPOSE_IMPORT) }
            .onFailure { status.text = "Не удалось открыть выбор .tflite: ${it.message}" }
    }

    private fun importRtmposeModel(uri: Uri) {
        executeExclusive("RTMPOSE_IMPORT", "Проверяю и копирую RTMPose в хранилище пробника…") {
            val model = (contentResolver.openInputStream(uri)
                ?: error("Не удалось прочитать выбранный файл.")).use(rtmposeStore::importModel)
            showVerifiedRtmposeSelection(model)
            journal.info("rtmpose.import", "bytes=${model.file.length()}; sha256=${model.sha256}; tensor preflight runs before inference")
        }
    }

    private fun runImportedRtmpose(useDsp: Boolean) {
        val backend = if (useDsp) "QNN_DSP" else "CPU_REFERENCE_NO_DELEGATE"
        executeExclusive("RTMPOSE_RUN", "Запускаю отдельный RTMPose INT8 тест: $backend") {
            journal.begin()
            val model = currentRtmposeModel()
            journal.stage("RTMPOSE_INT8_RUN", "backend=$backend; bytes=${model.file.length()}; sha256=${model.sha256}")
            journal.info("rtmpose.evidence", "SYNTHETIC_TENSOR_BENCHMARK_ONLY; camera=false; accuracy=NOT_TESTED")
            if (useDsp) {
                DspModelProbe(this, model.file, journal, expectedRtmposeSha256 = model.sha256).use { it.run() }
            } else {
                ReferenceInterpreterProbe(this, model.file, journal, expectedRtmposeSha256 = model.sha256).use { it.run() }
            }
        }
    }

    private fun requestBundleExport() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "nextvrera-qnn-dsp-diagnostics.zip")
        }
        runCatching { startActivityForResult(intent, REQUEST_EXPORT_ZIP) }
            .onFailure { status.text = "Не удалось открыть сохранение ZIP: ${it.message}" }
    }

    @Deprecated("Use Activity Result APIs in a future UI cleanup; this module intentionally keeps its UI dependency-light.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        if (requestCode == REQUEST_RTMPOSE_IMPORT) {
            importRtmposeModel(uri)
            return
        }
        if (requestCode != REQUEST_EXPORT_ZIP) return
        worker.execute {
            val result = runCatching {
                val stream = contentResolver.openOutputStream(uri)
                    ?: error("Could not open ZIP destination.")
                stream.use { DiagnosticBundleExporter.writeZip(this, it, journal) }
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    status.text = journal.snapshot() + if (result.isSuccess) {
                        "\n\nZIP-диагностика экспортирована."
                    } else {
                        "\n\nОшибка экспорта ZIP: ${result.exceptionOrNull()?.message}"
                    }
                }
            }
        }
    }

    private fun updateStatus(value: String) {
        runOnUiThread { if (!isFinishing && !isDestroyed) status.text = value }
    }

    private fun setBusy(value: Boolean) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                install.isEnabled = !value
                probe.isEnabled = !value && modelsReady
                reference.isEnabled = !value && modelsReady
                export.isEnabled = !value
                importRtmpose.isEnabled = !value
                removeRtmpose.isEnabled = !value && rtmposeHasSelection
                compareRtmpose.isEnabled = !value && rtmposeReady
                probeRtmposeDsp.isEnabled = !value && rtmposeReady
                probeRtmposeCpu.isEnabled = !value && rtmposeReady
            }
        }
    }

    private fun updateButtons() {
        if (!::install.isInitialized) return
        val enabled = !busy.get()
        install.isEnabled = enabled
        probe.isEnabled = enabled && modelsReady
        reference.isEnabled = enabled && modelsReady
        export.isEnabled = enabled
        importRtmpose.isEnabled = enabled
        removeRtmpose.isEnabled = enabled && rtmposeHasSelection
        compareRtmpose.isEnabled = enabled && rtmposeReady
        rtmposeSelectionLabel.text = rtmposeSelectionStatus
        probeRtmposeDsp.isEnabled = enabled && rtmposeReady
        probeRtmposeCpu.isEnabled = enabled && rtmposeReady
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_EXPORT_ZIP = 8031
        private const val REQUEST_RTMPOSE_IMPORT = 8032
    }
}
