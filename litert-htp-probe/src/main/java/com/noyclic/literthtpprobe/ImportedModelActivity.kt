package com.noyclic.literthtpprobe

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.database.Cursor
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.tensorflow.lite.Interpreter
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ImportedModelActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NextVRera-Imported-HTP").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)
    private lateinit var fileInfo: TextView
    private lateinit var status: TextView
    private lateinit var chooseButton: Button
    private lateinit var runButton: Button
    private lateinit var copyButton: Button
    @Volatile private var modelReady = false
    @Volatile private var latestReport = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
            setBackgroundColor(Color.BLACK)
        }
        root.addView(TextView(this).apply {
            text = "RTMPose INT8 · QNN HTP CHECK"; textSize = 18f
            setTextColor(Color.WHITE); typeface = android.graphics.Typeface.MONOSPACE
        })
        root.addView(TextView(this).apply {
            text = "Выбери экспортированный .tflite. Проверим файл и попробуем создать QNN HTP delegate."
            textSize = 13f; setTextColor(0xffb8c5d0.toInt()); setPadding(0, 8, 0, 8)
        })
        chooseButton = Button(this).apply {
            text = "ВЫБРАТЬ .TFLITE ИЗ ФАЙЛОВ"; setOnClickListener { chooseModel() }
        }
        root.addView(chooseButton)
        fileInfo = TextView(this).apply {
            text = "Модель ещё не выбрана."; textSize = 12f
            setTextColor(0xffe0e8ef.toInt()); typeface = android.graphics.Typeface.MONOSPACE
            setPadding(8, 8, 8, 8)
        }
        root.addView(fileInfo)
        runButton = Button(this).apply {
            text = "ЗАПУСТИТЬ QNN HTP ПРОВЕРКУ"; isEnabled = false
            setOnClickListener { runSelectedModel() }
        }
        root.addView(runButton)
        copyButton = Button(this).apply {
            text = "КОПИРОВАТЬ ДИАГНОСТИКУ"; isEnabled = false
            setOnClickListener { copyReport() }
        }
        root.addView(copyButton)
        root.addView(Button(this).apply { text = "НАЗАД"; setOnClickListener { finish() } })

        val scroll = ScrollView(this)
        status = TextView(this).apply {
            text = "Готов к импорту модели."; textSize = 12f
            setTextColor(0xffe0e8ef.toInt()); typeface = android.graphics.Typeface.MONOSPACE
            setPadding(12, 12, 12, 12); setBackgroundColor(0xff101820.toInt())
        }
        scroll.addView(status)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        refreshImportedModel()
    }

    private fun chooseModel() {
        if (busy.get()) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
        }
        try { startActivityForResult(intent, REQUEST_IMPORT_MODEL) }
        catch (error: Exception) {
            showReport("FILE PICKER FAILED\n${error.javaClass.simpleName}: ${error.message}")
        }
    }

    @Deprecated("Uses the Activity result callback for compatibility with the isolated probe APK.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_IMPORT_MODEL || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (!busy.compareAndSet(false, true)) return
        setBusy(true); setStatus("Копирование в приватную папку, проверка TFL3 и SHA-256…")
        worker.execute {
            try {
                val imported = ImportedTfliteModelStore.import(this, uri, displayName(uri))
                modelReady = true
                showReport(
                    "MODEL IMPORT VERIFIED\nSource name: ${imported.displayName}\n" +
                    "Size: ${imported.byteSize} bytes\nSHA-256: ${imported.sha256}\n" +
                    "FlatBuffer: TFL3 PASS\nStorage: app-private noBackupFilesDir\nQNN inference has not started."
                )
                runOnUiThread {
                    if (!isFinishing) fileInfo.text =
                        "Файл: ${imported.displayName}\nРазмер: ${imported.byteSize} bytes\nSHA-256: ${imported.sha256}"
                }
            } catch (error: Throwable) {
                modelReady = false
                showReport("IMPORT FAILED\n${error.javaClass.simpleName}: ${error.message}")
            } finally { busy.set(false); setBusy(false) }
        }
    }

    private fun displayName(uri: Uri): String? {
        var cursor: Cursor? = null
        return try {
            cursor = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (cursor != null && cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index) else null
            } else null
        } catch (_: Exception) { null } finally { cursor?.close() }
    }

    private fun refreshImportedModel() {
        worker.execute {
            val model = ImportedTfliteModelStore.installed(this)
            modelReady = model != null
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                fileInfo.text = model?.let {
                    "Файл: ${it.displayName}\nРазмер: ${it.byteSize} bytes\nSHA-256: ${it.sha256}"
                } ?: "Модель ещё не выбрана."
                runButton.isEnabled = modelReady
            }
        }
    }

    private fun runSelectedModel() {
        if (!busy.compareAndSet(false, true)) return
        setBusy(true); setStatus("Повторная проверка SHA-256. Инициализация QNN HTP delegate…")
        worker.execute {
            try {
                val imported = ImportedTfliteModelStore.installed(this)
                    ?: throw IllegalStateException("Imported model is missing or failed integrity verification.")
                inspectRtmposeTensorContract(imported.file)
                val result = HtpModelProbe(this, imported.file).use { it.run() }
                RtmposeHandModelContract.validate(result)
                showReport(buildString {
                    append("USER-SELECTED TFLITE · QNN HTP DELEGATE DIAGNOSTIC\n")
                    append("File: ${imported.displayName}\nBytes: ${imported.byteSize}\nSHA-256: ${imported.sha256}\n")
                    append("Inputs:\n")
                    result.inputs.forEach { append("  ${it.name} ${it.shape} ${it.type} ${it.bytes} bytes\n") }
                    append("Outputs:\n")
                    result.outputs.forEach { append("  ${it.name} ${it.shape} ${it.type} ${it.bytes} bytes\n") }
                    append("Warm-up: ${"%.2f".format(result.warmupMs)} ms\n")
                    append("Median: ${"%.2f".format(result.medianMs)} ms · P95: ${"%.2f".format(result.p95Ms)} ms\n")
                    append("Delegate placement: ${result.placement}\nExecution evidence: ${result.executionEvidence}\n")
                    append("Input is zero-filled synthetic data; this is not hand detection.\n")
                    append("QNN HTP requested; full operator placement and CPU fallback are not verified.\n")
                    append("The main NextVRera runtime and MediaPipe were not changed.")
                })
            } catch (error: Throwable) {
                showReport("QNN HTP PROBE FAILED\n${error.javaClass.simpleName}: ${error.message}\nThis does not alter or disable MediaPipe.")
            } finally { busy.set(false); setBusy(false) }
        }
    }


    /** Inspect tensor metadata on CPU before creating a QNN delegate for an imported model. */
    private fun inspectRtmposeTensorContract(file: java.io.File) {
        val options = Interpreter.Options().apply {
            setUseNNAPI(false)
            setUseXNNPACK(false)
            setNumThreads(1)
        }
        val cpuInspector = Interpreter(file, options)
        try {
            val inputs = (0 until cpuInspector.inputTensorCount).map { index ->
                val tensor = cpuInspector.getInputTensor(index)
                TensorInfo(index, tensor.name(), tensor.shape().toList(), tensor.dataType().name, tensor.numBytes())
            }
            val outputs = (0 until cpuInspector.outputTensorCount).map { index ->
                val tensor = cpuInspector.getOutputTensor(index)
                TensorInfo(index, tensor.name(), tensor.shape().toList(), tensor.dataType().name, tensor.numBytes())
            }
            RtmposeHandModelContract.validate(
                HtpReport(
                    model = file.name,
                    inputs = inputs,
                    outputs = outputs,
                    warmupMs = 0.0,
                    medianMs = 0.0,
                    p95Ms = 0.0
                )
            )
        } finally {
            cpuInspector.close()
        }
    }

    private fun showReport(value: String) { latestReport = value; setStatus(value) }
    private fun setStatus(value: String) { runOnUiThread { if (!isFinishing) status.text = value } }
    private fun setBusy(value: Boolean) {
        runOnUiThread {
            if (!isFinishing) {
                chooseButton.isEnabled = !value
                runButton.isEnabled = !value && modelReady
                copyButton.isEnabled = !value && latestReport.isNotBlank()
            }
        }
    }
    private fun copyReport() {
        if (latestReport.isBlank()) return
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("NextVRera RTMPose HTP report", latestReport))
        Toast.makeText(this, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
    }
    override fun onDestroy() { worker.shutdownNow(); super.onDestroy() }
    companion object { private const val REQUEST_IMPORT_MODEL = 7105 }
}
