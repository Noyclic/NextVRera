package com.noyclic.questphonexr.catalog

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import com.noyclic.questphonexr.runtime.AndroidRuntimeBrokerContract
import com.noyclic.questphonexr.runtime.AndroidRuntimeBrokerProbe
import com.noyclic.questphonexr.runtime.EndXrGameCameraScope
import com.noyclic.questphonexr.runtime.EndXrHandTrackingService
import com.noyclic.questphonexr.runtime.EndXrLaunchCapture
import com.noyclic.questphonexr.runtime.EndXrInputAccessManager
import com.noyclic.questphonexr.runtime.EndXrRuntimeEventContentProvider
import com.noyclic.questphonexr.runtime.EndXrRuntimeTraceJournal
import com.noyclic.questphonexr.runtime.RuntimeBrokerAbiSelector
import com.noyclic.questphonexr.ui.applyNextVreraStyle
import com.noyclic.questphonexr.ui.nextVreraToneFor
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

internal class LaunchDiagnosticExportState : ViewModel() {
    var pending: LaunchDiagnosticArchive? = null
}

/** Imports APK archives into app-private storage and displays static compatibility reports. */
class ApkImportActivity : ComponentActivity() {
    private lateinit var entriesContainer: LinearLayout
    private lateinit var statusView: TextView
    private val store by lazy { ImportedApkStore(this) }
    private val importExecutor = Executors.newSingleThreadExecutor()
    private val pendingAuditIds = mutableSetOf<String>()
    private val launchDiagnosticExport by viewModels<LaunchDiagnosticExportState>()
    private val lastLaunchCards by lazy { getSharedPreferences("apk_launch_cards", MODE_PRIVATE) }
    private var pendingLaunchCardInfoId: String? = null
    private var pendingLaunchReport: String? = null
    private var androidLaunchObservation: AndroidLaunchObservation? = null
    private var pendingLaunchTitle: String = "Диагностика запуска Quest APK"
    private var awaitingBrokerReturnForEndXrId: String? = null
    private var pendingCameraLaunch: PendingEndXrLaunch? = null
    private var gameCameraScope = EndXrGameCameraScope()
    private var awaitingInstallPermissionForInfoId: String? = null
    private var pendingInstallResultInfoId: String? = null
    private var pendingRuntimeTelemetryPackage: String? = null
    private var pendingRuntimeTelemetryBaselineSequence: Long? = null
    private var pendingRuntimeTraceGranted: Boolean = false
    private var runtimeTelemetryCheckGeneration: Long = 0L
    private var launchVerificationGeneration: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val returnToShellAfterLaunchReport: Boolean by lazy {
        intent.getBooleanExtra(EXTRA_RETURN_TO_SHELL, false)
    }
    private var endXrPrepDialog: AlertDialog? = null
    private val endXrPrepRows = mutableMapOf<String, TextView>()
    private var endXrPrepActionButton: Button? = null

    private data class PendingEndXrLaunch(
        val infoId: String,
        val brokerReport: String,
        val inputIpcGranted: Boolean,
        val cameraPermissionGranted: Boolean? = null,
        val runtimeTraceGranted: Boolean = false
    )

    private data class RuntimeTelemetrySnapshot(
        val sequence: Long,
        val eventName: String,
        val eventElapsedRealtimeNanos: Long,
        val callerPackage: String,
        val runtimePid: Int,
        val instanceId: String,
        val sessionId: String,
        val sessionRunning: Boolean,
        val sessionSeen: Boolean,
        val sessionEverRunning: Boolean,
        val frameCount: Long,
        val traceJsonLines: String,
        val lifecycleSequence: Long,
        val instanceCreationSequence: Long
    )

    private val endXrCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingCameraLaunch ?: return@registerForActivityResult
        pendingCameraLaunch = null
        val info = store.getAll().firstOrNull { it.id == pending.infoId }
        if (info == null) {
            statusView.text = "APK пропал из локальной библиотеки; запуск отменён."
            return@registerForActivityResult
        }
        startEndXrManagedLaunch(
            info,
            pending.copy(cameraPermissionGranted = granted)
        )
    }

    private val launchZipDestination = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val archive = launchDiagnosticExport.pending
        launchDiagnosticExport.pending = null
        if (uri == null || archive == null) return@registerForActivityResult

        importExecutor.execute {
            val result = runCatching {
                val output = checkNotNull(contentResolver.openOutputStream(uri, "wt")) {
                    "Android не открыл выбранный файл."
                }
                archive.writeTo(output)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val message = result.fold(
                    onSuccess = { "ZIP с диагностикой сохранён." },
                    onFailure = { "Не удалось сохранить ZIP: " + (it.localizedMessage ?: "ошибка записи") }
                )
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private val documentPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importApk(uri)
    }

    private val packageInstallResult = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val infoId = pendingInstallResultInfoId ?: return@registerForActivityResult
        pendingInstallResultInfoId = null
        val info = store.getAll().firstOrNull { it.id == infoId }
            ?: return@registerForActivityResult
        val installedVersionCode = installedPackageVersionCode(info.packageName)
        val installMatch = classifyImportedApkInstall(info.versionCode, installedVersionCode)
        val message = when (installMatch) {
            ImportedApkInstallMatch.MATCHES_IMPORTED_VERSION ->
                "Установка подтверждена: ${info.displayName} · версия ${info.versionName.ifBlank { info.versionCode.toString() }}. Теперь доступен запуск."
            ImportedApkInstallMatch.DIFFERENT_VERSION ->
                "В Android установлена версия $installedVersionCode, а импортирована ${info.versionCode}. NextVRera не запустит её под видом проверенной версии; попробуй переустановить импортированный APK."
            ImportedApkInstallMatch.NOT_INSTALLED ->
                "Android не подтвердил установку ${info.displayName} (resultCode=${result.resultCode}). Установщик мог быть отменён или отклонить APK."
        }
        statusView.text = message
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        renderEntries()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        gameCameraScope = EndXrGameCameraScope(
            savedInstanceState?.getString("endxr_game_camera_scope"),
            savedInstanceState?.getBoolean("endxr_game_camera_dispatched") == true
        )
        buildScreen()
        renderEntries()
    }

    override fun onResume() {
        super.onResume()
        val trackerAtReturn = if (pendingLaunchReport != null && pendingRuntimeTraceGranted) {
            EndXrHandTrackingService.diagnosticReport()
        } else null
        stopOwnedGameCamera(gameCameraScope.takeAfterReturn())
        if (::entriesContainer.isInitialized) renderEntries()
        val installPermissionInfoId = awaitingInstallPermissionForInfoId
        if (installPermissionInfoId != null && packageManager.canRequestPackageInstalls()) {
            awaitingInstallPermissionForInfoId = null
            mainHandler.post {
                val info = store.getAll().firstOrNull { it.id == installPermissionInfoId }
                if (info != null && !isFinishing && !isDestroyed) installOnAndroid(info)
            }
        }
        val report = pendingLaunchReport
        if (report != null) {
            pendingLaunchReport = null
            val androidEvidence = androidLaunchObservation?.onResume(SystemClock.uptimeMillis())
            androidLaunchObservation = null
            val updatedReport = report + androidEvidence?.toReportText().orEmpty()
            val expectedPackage = pendingRuntimeTelemetryPackage
            if (expectedPackage != null) {
                pollRuntimeTelemetryAfterReturn(
                    title = pendingLaunchTitle,
                    report = updatedReport,
                    androidEvidence = androidEvidence,
                    trackerAtReturn = trackerAtReturn,
                    expectedPackage = expectedPackage,
                    baselineSequence = pendingRuntimeTelemetryBaselineSequence,
                    generation = runtimeTelemetryCheckGeneration,
                    attempt = 0
                )
            } else {
                // Ordinary Android launches do not grant EndXR runtime telemetry.
                // Do not make their return path wait for an event it cannot receive.
                showLaunchDiagnostic(pendingLaunchTitle, updatedReport, androidEvidence = androidEvidence)
            }
        }

        val pendingId = awaitingBrokerReturnForEndXrId
        if (pendingId != null) {
            awaitingBrokerReturnForEndXrId = null
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                val info = store.getAll().firstOrNull { it.id == pendingId } ?: return@post
                val broker = runCatching { AndroidRuntimeBrokerProbe.inspect(this, runtimeAbiFor(info)) }
                    .getOrNull()
                if (broker?.endXrIsLikelySelected == true) {
                    updateEndXrPrepStep(
                        "broker",
                        "EndXR снова подтверждён как вероятный кандидат Loader.",
                        0xFF8FE0B5.toInt()
                    )
                    continueEndXrManagedLaunch(info, broker.toDisplayText())
                } else {
                    val status = broker?.toDisplayText()
                        ?: "Не удалось повторно прочитать RuntimeBroker."
                    updateEndXrPrepStep(
                        "broker",
                        "EndXR всё ещё не выбран. Повтори проверку после выбора в Broker.",
                        0xFFFFD28A.toInt()
                    )
                    endXrPrepActionButton?.apply {
                        isEnabled = true
                        text = "Проверить снова"
                    }
                    statusView.text = "EndXR пока не подтверждён как активный runtime. Проверь выбор в Runtime Broker и повтори запуск.\n$status"
                    Toast.makeText(
                        this,
                        "EndXR всё ещё не выбран. NextVRera не будет запускать игру как будто перехват уже включён.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    override fun onPause() {
        androidLaunchObservation?.onPause(SystemClock.uptimeMillis())
        super.onPause()
    }

    override fun onStop() {
        androidLaunchObservation?.onStop(SystemClock.uptimeMillis())
        launchVerificationGeneration++
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("endxr_game_camera_scope", gameCameraScope.token)
        outState.putBoolean("endxr_game_camera_dispatched", gameCameraScope.dispatched)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        stopOwnedGameCamera(if (isFinishing) gameCameraScope.takeAny() else gameCameraScope.takeOnCancel())
        importExecutor.shutdown()
        super.onDestroy()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(12))
            setBackgroundResource(com.noyclic.questphonexr.R.drawable.bg_nextvrera_atmosphere)
        }
        val backDestination = if (returnToShellAfterLaunchReport) "← XR Shell" else "← Библиотека"
        root.addView(button(backDestination).apply { setOnClickListener { finish() } },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(text("NextVRera  /  ФАЙЛЫ ИГР", 12f, 0xFF9CA9BC.toInt(), Typeface.BOLD))
        root.addView(text("Импорт APK", 28f, Color.WHITE, Typeface.BOLD))
        root.addView(text(
            "Выбери APK через системный файловый менеджер. QuestPhoneXR скопирует его в своё закрытое хранилище и прочитает метаданные.",
            13f, 0xFFD0D7E2.toInt()
        ).apply { setPadding(0, dp(4), 0, dp(10)) })

        root.addView(text(
            "Важно: импорт не устанавливает и не запускает игру. Здесь мы проверяем манифест, Android API, ABI и VR-признаки. Совместимость с будущей XR-оболочкой проверяется отдельно.",
            12f, 0xFFFFD28A.toInt()
        ).apply {
            background = rounded(0xFF29251D.toInt(), dp(10).toFloat())
            setPadding(dp(12), dp(10), dp(12), dp(10))
        })

        root.addView(button("Выбрать APK из файлов").apply {
            setOnClickListener {
                documentPicker.launch(arrayOf(
                    "application/vnd.android.package-archive",
                    "application/octet-stream"
                ))
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(10) })

        statusView = text("Файлы хранятся только внутри QuestPhoneXR.", 12f, 0xFF9CA9BC.toInt())
            .apply { setPadding(0, dp(8), 0, dp(8)) }
        root.addView(statusView)

        entriesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(entriesContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })

        val pageScroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(root)
        }
        setContentView(pageScroll)
    }

    private fun importApk(uri: Uri) {
        val originalName = queryDisplayName(uri)
        statusView.text = "Копирование и анализ APK…"
        importExecutor.execute {
            var temporaryFile: File? = null
            var finalFile: File? = null
            val result = runCatching {
                val directory = File(filesDir, "imported-apks")
                if (!directory.exists() && !directory.mkdirs()) {
                    error("Не удалось создать каталог импорта.")
                }
                val id = UUID.randomUUID().toString().replace("-", "")
                val temp = File(directory, "incoming-$id.apk")
                temporaryFile = temp
                contentResolver.openInputStream(uri)?.use { input ->
                    temp.outputStream().use { output -> input.copyTo(output) }
                } ?: error("Файловый провайдер не открыл APK.")
                if (temp.length() == 0L) error("Выбранный файл пуст.")

                val inspected = ApkArchiveInspector.inspect(
                    applicationContext,
                    temp,
                    id,
                    originalName
                )
                val safePackage = inspected.packageName.replace(Regex("[^A-Za-z0-9_.-]"), "_")
                val savedName = "${safePackage}_${inspected.versionCode}_${id.take(8)}.apk"
                val destination = File(directory, savedName)
                if (!temp.renameTo(destination)) {
                    temp.copyTo(destination, overwrite = true)
                    temp.delete()
                }
                finalFile = destination
                inspected.copy(
                    fileName = savedName,
                    sizeBytes = destination.length(),
                    importedAtEpochMs = System.currentTimeMillis()
                )
            }
            if (result.isFailure) {
                temporaryFile?.delete()
                finalFile?.delete()
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.fold(
                    onSuccess = { info ->
                        store.save(info)
                        statusView.text = "Импортирован: ${info.displayName} · ${formatSize(info.sizeBytes)}"
                        renderEntries()
                        Toast.makeText(this, "APK добавлен в локальную библиотеку.", Toast.LENGTH_SHORT).show()
                    },
                    onFailure = { error ->
                        statusView.text = "Не удалось импортировать APK: ${error.message ?: "ошибка чтения"}"
                    }
                )
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "unknown.apk"
    }

    private fun renderEntries() {
        if (!::entriesContainer.isInitialized) return
        entriesContainer.removeAllViews()
        val entries = store.getAll().sortedByDescending { it.importedAtEpochMs }
        if (entries.isEmpty()) {
            entriesContainer.addView(text(
                "Пока нет импортированных APK. Нажми «Выбрать APK из файлов», чтобы добавить первую сборку.",
                14f, 0xFFB8C2D0.toInt()
            ).apply { setPadding(0, dp(16), 0, dp(16)) })
            return
        }
        entries.forEach { info ->
            val archive = File(filesDir, "imported-apks/${info.fileName}")
            val missing = info.requiredFeatures.filterNot {
                packageManager.hasSystemFeature(it)
            }.toSet()
            val assessment = ApkRuntimeCompatibility.cachedAssessment(
                info = info,
                archive = archive,
                deviceApiLevel = android.os.Build.VERSION.SDK_INT,
                supportedAbis = android.os.Build.SUPPORTED_ABIS.toList(),
                missingRequiredFeatures = missing,
                installedNativeLibraryDir = installedNativeLibraryDirFor(info)
            )
            entriesContainer.addView(createEntryCard(info, assessment))
            if (assessment == null && archive.isFile) scheduleRuntimeAssessment(info)
        }
    }

    private fun scheduleRuntimeAssessment(info: ImportedApkInfo) {
        if (!pendingAuditIds.add(info.id)) return
        runCatching {
            importExecutor.execute {
                runCatching { assessImportedApk(info) }
                runOnUiThread {
                    pendingAuditIds.remove(info.id)
                    if (!isFinishing && !isDestroyed) renderEntries()
                }
            }
        }.onFailure {
            pendingAuditIds.remove(info.id)
        }
    }

    private fun createEntryCard(
        info: ImportedApkInfo,
        runtimeAssessment: ApkRuntimeAssessment?
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFF202630.toInt(), dp(12).toFloat())
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        card.addView(text(info.displayName, 18f, Color.WHITE, Typeface.BOLD))
        card.addView(text(info.packageName, 12f, 0xFF9BC7F5.toInt()))
        card.addView(text(
            "Версия: ${info.versionName.ifBlank { "без номера" }} (${info.versionCode}) · ${formatSize(info.sizeBytes)}",
            12f, 0xFFD0D7E2.toInt()
        ).apply { setPadding(0, dp(4), 0, 0) })
        val installedVersionCode = installedPackageVersionCode(info.packageName)
        val installMatch = classifyImportedApkInstall(info.versionCode, installedVersionCode)
        val installStatus = when (installMatch) {
            ImportedApkInstallMatch.NOT_INSTALLED ->
                "Android: не установлено · APK пока только импортирован в NextVRera"
            ImportedApkInstallMatch.MATCHES_IMPORTED_VERSION ->
                "Android: установлена та же версия · совпадение APK проверяется перед запуском"
            ImportedApkInstallMatch.DIFFERENT_VERSION ->
                "Android: установлена версия $installedVersionCode, импортирована ${info.versionCode}"
        }
        card.addView(text(
            installStatus,
            12f,
            if (installMatch == ImportedApkInstallMatch.MATCHES_IMPORTED_VERSION) 0xFF8FE0B5.toInt() else 0xFFFFD28A.toInt(),
            Typeface.BOLD
        ).apply { setPadding(0, dp(7), 0, dp(3)) })
        val hasLauncherActivity = packageManager.getLaunchIntentForPackage(info.packageName) != null
        val launchAvailability = ApkLaunchAvailability.evaluate(
            installMatch, hasLauncherActivity, runtimeAssessment != null,
            File(filesDir, "imported-apks/${info.fileName}").isFile
        )
        val canLaunchImportedVersion = launchAvailability == ApkLaunchAvailability.READY
        card.addView(text(launchAvailability.explanation, 12f, 0xFFD0D7E2.toInt())
            .apply { setPadding(0, dp(4), 0, dp(6)) })
        ApkLaunchCardResult.decode(lastLaunchCards.getString(info.id, null))?.let { result ->
            card.addView(text(result.lines()[1], 12f, 0xFF9BC7F5.toInt(), Typeface.BOLD))
            card.addView(button("Последняя попытка · открыть итог").apply {
                setOnClickListener { showLaunchCardSummary(info, result) }
            })
        }
        card.addView(text(
            "Android API: минимум ${info.minSdk}, target ${info.targetSdk}",
            12f, 0xFFB8C7DB.toInt()
        ))
        card.addView(text(
            "Нативные ABI: ${info.nativeAbis.takeIf { it.isNotEmpty() }?.joinToString() ?: "не обнаружены"}",
            12f, 0xFFB8C7DB.toInt()
        ))
        if (info.requiredFeatures.isNotEmpty()) {
            card.addView(text(
                "Обязательные функции: ${info.requiredFeatures.joinToString()}",
                11f, 0xFFB8C7DB.toInt()
            ).apply { setPadding(0, dp(3), 0, 0) })
        }
        addPermissionDiagnostics(card, info, installMatch == ImportedApkInstallMatch.MATCHES_IMPORTED_VERSION)
        val report = ApkCompatibilityAnalyzer.warnings(this, info)
        report.forEach { warning ->
            card.addView(text("• $warning", 12f, 0xFFFFD28A.toInt())
                .apply { setPadding(0, dp(6), 0, 0) })
        }

        if (runtimeAssessment == null) {
            card.addView(text(
                "Анализ APK выполняется в фоне. Можно продолжать пользоваться библиотекой — экран не будет ждать сканирования нативных библиотек.",
                12f,
                0xFF9BC7F5.toInt()
            ).apply { setPadding(0, dp(9), 0, dp(3)) })
        } else {
            card.addView(text(
                "Маршрут совместимости: ${runtimeAssessment.route.label}",
                12f,
                if (runtimeAssessment.route == ApkLaunchRoute.ANDROID_APP_CANDIDATE) 0xFF8FE0B5.toInt() else 0xFFFFD28A.toInt(),
                Typeface.BOLD
            ).apply { setPadding(0, dp(9), 0, dp(3)) })
            card.addView(text(
                "Движок: ${runtimeAssessment.engine}" +
                    (runtimeAssessment.xrTechnologies.takeIf { it.isNotEmpty() }?.joinToString(
                        prefix = " · XR: "
                    ) ?: ""),
                11f,
                0xFFB8C7DB.toInt()
            ))
            val audit = runtimeAssessment.audit
            addAuditLine(card, "SHA-256", info.sha256.ifBlank { "не вычислен (старая запись)" })
            addAuditLine(card, "ABI-проверка", audit.abiSummary)
            addAuditLine(
                card,
                "Нативные библиотеки",
                audit.nativeLibraries.takeIf { it.isNotEmpty() }?.joinToString() ?: "не обнаружены"
            )
            audit.nativeElfReports.take(12).forEach { report ->
                val summary = buildString {
                    append(report.abi)
                    if (report.abiDirectoryMismatch) append(" · ABI FOLDER MISMATCH")
                    report.soname?.let { append(" · SONAME ").append(it) }
                    append(" · DT_NEEDED: ")
                        .append(report.neededLibraries.joinToString().ifBlank { "нет" })
                    if (report.importedLegacySymbols.isNotEmpty()) {
                        append(" · OVR imports: ")
                            .append(report.importedLegacySymbols.take(12).joinToString())
                    }
                    if (report.rpathEntries.isNotEmpty()) {
                        append(" · RPATH: ").append(report.rpathEntries.joinToString())
                    }
                    if (report.runpathEntries.isNotEmpty()) {
                        append(" · RUNPATH: ").append(report.runpathEntries.joinToString())
                    }
                }
                addAuditLine(card, "ELF · " + report.archivePath.substringAfterLast('/'), summary)
            }
            audit.nativeLegacyDependencyChecks.forEach { check ->
                val summary = buildString {
                    append(check.state.label)
                    append(" · imports=").append(check.importedSymbols.size)
                    append(" · exports=").append(check.exportedSymbols.size)
                    check.providerPath?.let { append(" · ").append(it) }
                    if (check.unresolvedSymbols.isNotEmpty()) {
                        append(" · unresolved=").append(check.unresolvedSymbols.take(8).joinToString())
                    }
                }
                addAuditLine(card, "VrApi link · " + check.abi, summary)
            }
            if (audit.sdkRuntimeMarkers.isNotEmpty()) {
                addAuditLine(card, "SDK / Runtime следы", audit.sdkRuntimeMarkers)
            }
            if (audit.manifestReferences.isNotEmpty()) {
                addAuditLine(card, "VR-записи манифеста", audit.manifestReferences)
            }
            if (audit.metadataValues.isNotEmpty()) {
                addAuditLine(card, "VR-значения метаданных", audit.metadataValues)
            }
            if (audit.componentReferences.isNotEmpty()) {
                addAuditLine(card, "VR-компоненты Android", audit.componentReferences)
            }
            if (audit.vendorRuntimeReferences.isNotEmpty()) {
                addAuditLine(card, "Meta/Oculus runtime-зависимости", audit.vendorRuntimeReferences)
            }
            if (audit.openXrExtensionReferences.isNotEmpty()) {
                addAuditLine(card, "OpenXR extension-строки в native-коде", audit.openXrExtensionReferences)
            }
            if (audit.openXrEntryPointReferences.isNotEmpty()) {
                addAuditLine(card, "OpenXR-вызовы в native-коде", audit.openXrEntryPointReferences)
            }
            if (audit.graphicsApiMarkers.isNotEmpty()) {
                addAuditLine(card, "Графические API-маркеры", audit.graphicsApiMarkers)
            }
            if (audit.requestedPermissions.isNotEmpty()) {
                addAuditLine(card, "Все разрешения из AndroidManifest", audit.requestedPermissions)
            }
            if (audit.requiredFeatures.isNotEmpty()) {
                addAuditLine(card, "Все uses-feature", audit.requiredFeatures)
            }
            if (audit.declaredActivities.isNotEmpty()) {
                addAuditLine(card, "Activities", audit.declaredActivities)
            }
            if (audit.declaredServices.isNotEmpty()) {
                addAuditLine(card, "Services", audit.declaredServices)
            }
            if (audit.declaredProviders.isNotEmpty()) {
                addAuditLine(card, "Providers", audit.declaredProviders)
            }
            if (runtimeAssessment.findings.isNotEmpty()) {
                card.addView(text(
                    "Карта совместимости с EndXR",
                    12f, 0xFF9BC7F5.toInt(), Typeface.BOLD
                ).apply { setPadding(0, dp(10), 0, dp(3)) })
                runtimeAssessment.findings.forEach { finding ->
                    val findingColor = when (finding.severity) {
                        ApkCompatibilityFindingSeverity.BLOCKER -> 0xFFFF8F8F.toInt()
                        ApkCompatibilityFindingSeverity.WARNING -> 0xFFFFD28A.toInt()
                        ApkCompatibilityFindingSeverity.INFO -> 0xFF9BC7F5.toInt()
                    }
                    card.addView(text(
                        "${finding.severity.label} · ${finding.title}",
                        11f, findingColor, Typeface.BOLD
                    ).apply { setPadding(0, dp(6), 0, dp(2)) })
                    card.addView(text("Доказательства: ${finding.evidence}", 10f, 0xFFB8C7DB.toInt()))
                    card.addView(text("Что это значит: ${finding.impact}", 10f, 0xFFAAB4C2.toInt()))
                    card.addView(text("Следующий шаг: ${finding.nextStep}", 10f, 0xFFAAB4C2.toInt()))
                }
            }
            runtimeAssessment.details.forEach { detail ->
                card.addView(text("• $detail", 11f, 0xFFAAB4C2.toInt())
                    .apply { setPadding(0, dp(4), 0, 0) })
            }
        }
        if (runtimeAssessment != null) {
            card.addView(text(
                "Отчёты для разработки",
                12f, 0xFF9BC7F5.toInt(), Typeface.BOLD
            ).apply { setPadding(0, dp(10), 0, dp(2)) })
            card.addView(text(
                "Подготовь готовое задание для ИИ, сухой технический отчёт или полный пакет диагностики. Все три варианта строятся из результатов именно этого APK.",
                10f, 0xFFAAB4C2.toInt()
            ).apply { setPadding(0, 0, 0, dp(4)) })
            card.addView(button("Скопировать задание для ChatGPT / Claude").apply {
                setOnClickListener {
                    val context = developmentReportContext(info, runtimeAssessment)
                    copyDevelopmentReport(
                        "NextVRera · задание для ИИ",
                        ApkDevelopmentReportGenerator.aiTaskPrompt(context),
                        "Готовое задание для разработки скопировано."
                    )
                }
            })
            card.addView(button("Скопировать технический отчёт").apply {
                setOnClickListener {
                    val context = developmentReportContext(info, runtimeAssessment)
                    copyDevelopmentReport(
                        "NextVRera · технический APK-отчёт",
                        ApkDevelopmentReportGenerator.technicalReport(context),
                        "Технический APK-отчёт скопирован."
                    )
                }
            })
            card.addView(button("Скопировать полный отчёт").apply {
                setOnClickListener {
                    val context = developmentReportContext(info, runtimeAssessment)
                    copyDevelopmentReport(
                        "NextVRera · полный APK-отчёт",
                        ApkDevelopmentReportGenerator.fullReport(context),
                        "Полный APK-отчёт скопирован."
                    )
                }
            })
        }
        card.addView(text(
            "Импортировано: " + SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
                .format(Date(info.importedAtEpochMs)),
            11f, 0xFF8994A5.toInt()
        ).apply { setPadding(0, dp(7), 0, dp(5)) })
        card.addView(button(
            if (canLaunchImportedVersion && runtimeAssessment?.route == ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE) {
                "Обычный запуск Android · без EndXR"
            } else if (canLaunchImportedVersion) {
                "Открыть установленное приложение"
            } else {
                launchAvailability.disabledLabel
            }
        ).apply {
            isEnabled = canLaunchImportedVersion
            setOnClickListener { launchInstalled(info) }
        })
        if (runtimeAssessment?.route == ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE) {
            card.addView(button(
                if (canLaunchImportedVersion) {
                    "Запустить через NextVRera + EndXR"
                } else {
                    "EndXR: " + launchAvailability.disabledLabel
                }
            ).apply {
                isEnabled = canLaunchImportedVersion
                setOnClickListener { launchThroughNextVreraEndXr(info) }
            })
        }
        card.addView(button("Установить на Android").apply {
            isEnabled = launchAvailability != ApkLaunchAvailability.IMPORT_AGAIN
            setOnClickListener { installOnAndroid(info) }
        })
        card.addView(button("Удалить импорт").apply {
            setOnClickListener {
                AlertDialog.Builder(this@ApkImportActivity)
                    .setTitle("Удалить APK?")
                    .setMessage("Файл «${info.originalName}» будет удалён из хранилища QuestPhoneXR.")
                    .setNegativeButton("Отмена", null)
                    .setPositiveButton("Удалить") { _, _ ->
                        store.remove(info.id)
                        lastLaunchCards.edit().remove(info.id).apply()
                        renderEntries()
                        statusView.text = "Локальный APK удалён."
                    }
                    .show()
            }
        })
        val params = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
        card.layoutParams = params
        return card
    }


    private fun launchInstalled(info: ImportedApkInfo) {
        if (!ensureImportedVersionInstalled(info)) return
        val launchIntent = packageManager.getLaunchIntentForPackage(info.packageName)
        val assessment = assessImportedApk(info)
        val brokerReport = runCatching {
            AndroidRuntimeBrokerProbe.inspect(this, runtimeAbiFor(info)).toDisplayText()
        }.getOrElse {
            "RuntimeBroker probe failed: ${it.message ?: it.javaClass.simpleName}"
        }

        if (launchIntent == null) {
            val report = buildLaunchReport(
                info, assessment, brokerReport, false, false, null,
                "Установленный пакет не предоставил Android launcher Activity."
            )
            val message = "Не найден экран запуска для пакета ${info.packageName}. Проверь, что APK действительно установлен целиком (включая split APK), а не только импортирован."
            statusView.text = message
            showLaunchDiagnostic("APK не удалось открыть", report)
            return
        }

        // Static APK heuristics must warn, not silently prevent the user from
        // testing an installed app. Quest/Meta markers do not prove that Android
        // cannot start its launcher Activity.
        if (assessment.route != ApkLaunchRoute.ANDROID_APP_CANDIDATE &&
            assessment.route != ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE
        ) {
            AlertDialog.Builder(this)
                .setTitle("Запуск с предупреждением")
                .setMessage(
                    assessment.details.joinToString("\n").ifBlank {
                        "Для этого APK совместимость не подтверждена."
                    } + "\n\nПопробовать открыть установленное приложение обычным способом Android?"
                )
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Всё равно открыть") { _, _ ->
                    startInstalledPackage(info, launchIntent, assessment, brokerReport)
                }
                .show()
            return
        }

        startInstalledPackage(info, launchIntent, assessment, brokerReport)
    }

    private fun startInstalledPackage(
        info: ImportedApkInfo,
        launchIntent: Intent,
        assessment: ApkRuntimeAssessment,
        brokerReport: String
    ) {
        verifyInstalledApkForLaunch(info) { identity ->
            if (identity.status == InstalledApkIdentityStatus.INSTALLATION_CHANGED) {
                showApkIdentityLaunchBlock(info, assessment, brokerReport, identity)
                return@verifyInstalledApkForLaunch
            }
            dispatchOrdinaryLaunch(info, launchIntent, assessment, brokerReport, identity)
        }
    }

    private fun dispatchOrdinaryLaunch(
        info: ImportedApkInfo,
        launchIntent: Intent,
        assessment: ApkRuntimeAssessment,
        brokerReport: String,
        identity: InstalledApkIdentity
    ) {
        // Ordinary Android launch is not an implicit consent to expose EndXR input.
        // Use the dedicated NextVRera + EndXR preflight for a scoped, user-approved URI grant.
        val ipcGranted = false

        runCatching {
            pendingLaunchTitle = "Отчёт после запуска: ${info.displayName}"
            pendingLaunchReport = buildLaunchReport(
                info, assessment, brokerReport, true, ipcGranted, null,
                "Android принял запрос startActivity.", installedIdentity = identity
            )
            startActivity(launchIntent)
            saveLaunchCard(info.id, ApkLaunchCardResult(false, true, false, null))
            androidLaunchObservation = AndroidLaunchObservation(SystemClock.uptimeMillis())
            val message = when {
                identity.status == InstalledApkIdentityStatus.DIFFERENT_BASE ->
                    "Android открыл установленную сборку. Её base APK отличается от импортированного."
                assessment.route == ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE ->
                    "Это обычный запуск Android без подготовки EndXR. Для Broker-проверки, разрешения ввода и фонового трекинга используй «Запустить через NextVRera + EndXR»."
                else ->
                    "Команда запуска отправлена Android. Это пока не подтверждает работу XR/Quest Runtime."
            }
            statusView.text = message
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }.onFailure { error ->
            saveLaunchCard(info.id, ApkLaunchCardResult(false, false, false, null), refresh = true)
            pendingLaunchReport = null
            androidLaunchObservation = null
            val message = error.message ?: error.javaClass.simpleName
            val report = buildLaunchReport(
                info, assessment, brokerReport, true, ipcGranted,
                message, "Android отклонил запуск Activity.", installedIdentity = identity
            )
            statusView.text = "Android не смог открыть ${info.displayName}: ${message}"
            showLaunchDiagnostic("Ошибка запуска APK", report)
        }
    }

    /**
     * Managed NextVRera path: verify the Loader's likely active Broker candidate,
     * obtain explicit package-scoped input approval, start camera tracking, then
     * launch the installed APK. It does not claim that the game called xrCreateInstance.
     */
    private fun launchThroughNextVreraEndXr(info: ImportedApkInfo) {
        if (!ensureImportedVersionInstalled(info)) return
        val launchIntent = packageManager.getLaunchIntentForPackage(info.packageName)
        if (launchIntent == null) {
            statusView.text = "Не найден launcher Activity для ${info.packageName}. Установи полный APK-набор (включая split APK), затем повтори."
            return
        }
        val assessment = assessImportedApk(info)
        if (assessment.route != ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE) {
            AlertDialog.Builder(this)
                .setTitle("EndXR preflight недоступен")
                .setMessage(assessment.details.joinToString("\n").ifBlank {
                    "APK не распознан как OpenXR-кандидат."
                })
                .setPositiveButton("Закрыть", null)
                .show()
            return
        }

        showEndXrLaunchPreparation(info, assessment)
    }

    private fun showEndXrLaunchPreparation(
        info: ImportedApkInfo,
        assessment: ApkRuntimeAssessment
    ) {
        endXrPrepDialog?.dismiss()
        endXrPrepRows.clear()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(20), dp(22), dp(18))
            setBackgroundResource(com.noyclic.questphonexr.R.drawable.bg_nextvrera_atmosphere)
        }
        root.addView(text("NEXTVRERA  /  ENDXR", 12f, 0xFF9BC7F5.toInt(), Typeface.BOLD))
        root.addView(text("Подготовка XR-сеанса", 25f, Color.WHITE, Typeface.BOLD)
            .apply { setPadding(0, dp(6), 0, dp(5)) })
        root.addView(text(
            info.displayName + "\n" + info.packageName,
            13f, 0xFFD0D7E2.toInt()
        ).apply { setPadding(0, 0, 0, dp(12)) })

        val steps = listOf(
            "apk" to ("1 · APK и ABI" to "Статическая проверка завершена."),
            "broker" to ("2 · RuntimeBroker" to "Ожидает проверки активного OpenXR runtime."),
            "input" to ("3 · Ввод и телеметрия EndXR" to "Ожидает отдельных разрешений: чтение controller_state и запись runtime_event."),
            "camera" to ("4 · Камера и MediaPipe" to "Ожидает разрешения и свежего кадра."),
            "launch" to ("5 · Запуск игры" to "Запрос запуска ещё не отправлен."),
            "capture" to ("6 · Связь игры с EndXR" to "Не подтверждена; нужен сигнал из процесса игры.")
        )
        for ((key, pair) in steps) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(0xFF202630.toInt(), dp(10).toFloat())
                setPadding(dp(12), dp(9), dp(12), dp(9))
            }
            card.addView(text(pair.first, 13f, Color.WHITE, Typeface.BOLD))
            val status = text(pair.second, 12f, 0xFF9CA9BC.toInt())
                .apply { setPadding(0, dp(3), 0, 0) }
            card.addView(status)
            endXrPrepRows[key] = status
            root.addView(card, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(7) })
        }

        root.addView(text(
            "RuntimeBroker показывает вероятного кандидата Loader, но не доказывает загрузку EndXR игрой. Подтверждение требует xrCreateInstance, xrCreateSession и реальной композиции projection layer.",
            11f, 0xFFFFD28A.toInt()
        ).apply {
            background = rounded(0xFF29251D.toInt(), dp(9).toFloat())
            setPadding(dp(11), dp(9), dp(11), dp(9))
        })

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val start = button("Проверить и подготовить").apply {
            setOnClickListener {
                isEnabled = false
                text = "Проверяем RuntimeBroker…"
                runEndXrLaunchPreflight(info)
            }
        }
        endXrPrepActionButton = start
        actions.addView(start, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(button("Назад").apply {
            setOnClickListener { endXrPrepDialog?.dismiss() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { leftMargin = dp(8) })
        root.addView(actions)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root)
        }
        val dialog = AlertDialog.Builder(this).setView(scroll).create()
        endXrPrepDialog = dialog
        dialog.setOnDismissListener {
            if (endXrPrepDialog === dialog) {
                stopOwnedGameCamera(gameCameraScope.takeOnCancel())
                pendingCameraLaunch = null
                launchVerificationGeneration++
                endXrPrepDialog = null
                endXrPrepActionButton = null
                endXrPrepRows.clear()
            }
        }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        updateEndXrPrepStep(
            "apk",
            "Готово · " + assessment.route.label + " · ABI: " + assessment.audit.abiSummary,
            0xFF8FE0B5.toInt()
        )
    }

    private fun updateEndXrPrepStep(
        key: String,
        value: String,
        color: Int = 0xFF9CA9BC.toInt()
    ) {
        endXrPrepRows[key]?.apply {
            text = value
            setTextColor(color)
        }
    }

    private fun runEndXrLaunchPreflight(info: ImportedApkInfo) {
        updateEndXrPrepStep("broker", "Читаем RuntimeBroker и ABI-кандидата…")
        val broker = runCatching {
            AndroidRuntimeBrokerProbe.inspect(this, runtimeAbiFor(info))
        }.getOrElse { error ->
            updateEndXrPrepStep(
                "broker",
                "Ошибка чтения RuntimeBroker: " + (error.message ?: error.javaClass.simpleName),
                0xFFFFD28A.toInt()
            )
            endXrPrepActionButton?.apply {
                isEnabled = true
                text = "Повторить проверку"
            }
            return
        }
        if (!broker.endXrIsLikelySelected) {
            updateEndXrPrepStep(
                "broker",
                "EndXR не выбран как вероятный кандидат Loader. Выбери его в Khronos RuntimeBroker.",
                0xFFFFD28A.toInt()
            )
            endXrPrepActionButton?.apply {
                isEnabled = true
                text = "Проверить снова после выбора"
            }
            showEndXrBrokerSelectionRequired(info, broker)
            return
        }
        updateEndXrPrepStep(
            "broker",
            "EndXR найден как вероятный кандидат Loader · ABI " + (broker.loaderAbi ?: "unknown") + ".",
            0xFF8FE0B5.toInt()
        )
        endXrPrepActionButton?.apply {
            isEnabled = false
            text = "Подготовка ввода и камеры…"
        }
        continueEndXrManagedLaunch(info, broker.toDisplayText())
    }

    private fun showEndXrBrokerSelectionRequired(
        info: ImportedApkInfo,
        broker: com.noyclic.questphonexr.runtime.RuntimeBrokerProbeReport
    ) {
        val details = buildString {
            appendLine("ABI проверки: ${broker.loaderAbi ?: "неизвестно"}")
            appendLine("Broker, который Loader будет опрашивать: ${broker.loaderSelectedBroker ?: "не найден"}")
            appendLine("Кандидат runtime: ${broker.loaderSelectedRuntimePackage ?: "не выбран"}")
            appendLine("Библиотека кандидата существует: ${broker.loaderSelectedRuntimeLibraryExists}")
            appendLine("EndXR выбран как кандидат: ${if (broker.endXrIsLikelySelected) "ДА" else "НЕТ"}")
            appendLine()
            appendLine("Открой Khronos Runtime Broker и выбери «EndXR Phone Runtime» (может отображаться как EndXR OpenXR Runtime).")
            appendLine("После возврата NextVRera автоматически перепроверит активный runtime. Игра не будет запущена до этого шага.")
        }
        AlertDialog.Builder(this)
            .setTitle("Сначала выбери EndXR")
            .setMessage(details)
            .setNegativeButton("Отмена") { _, _ ->
                awaitingBrokerReturnForEndXrId = null
            }
            .setPositiveButton("Открыть Runtime Broker") { _, _ ->
                awaitingBrokerReturnForEndXrId = info.id
                openInstallableRuntimeBroker()
            }
            .setNeutralButton("Открыть страницу Broker") { _, _ ->
                awaitingBrokerReturnForEndXrId = info.id
                runCatching {
                    startActivity(Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse(AndroidRuntimeBrokerContract.INSTALLABLE_BROKER_PLAY_STORE_URL)
                    ))
                }.onFailure { error ->
                    awaitingBrokerReturnForEndXrId = null
                    Toast.makeText(this, "Не удалось открыть страницу Broker: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    private fun openInstallableRuntimeBroker() {
        val brokerIntent = Intent().setClassName(
            AndroidRuntimeBrokerContract.INSTALLABLE_BROKER_PACKAGE,
            AndroidRuntimeBrokerContract.INSTALLABLE_BROKER_MAIN_ACTIVITY
        )
        runCatching { startActivity(brokerIntent) }
            .onFailure {
                runCatching {
                    startActivity(Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse(AndroidRuntimeBrokerContract.INSTALLABLE_BROKER_PLAY_STORE_URL)
                    ))
                }.onFailure { error ->
                    awaitingBrokerReturnForEndXrId = null
                    Toast.makeText(this, "Не удалось открыть Runtime Broker: ${error.message ?: "приложение недоступно"}", Toast.LENGTH_LONG).show()
                }
            }
    }

    private fun continueEndXrManagedLaunch(
        info: ImportedApkInfo,
        brokerReport: String
    ) {
        if (!ensureImportedVersionInstalled(info)) return
        val launchIntent = packageManager.getLaunchIntentForPackage(info.packageName)
        if (launchIntent == null) {
            statusView.text = "Приложение больше не предоставляет launcher Activity."
            return
        }
        val assessment = assessImportedApk(info)
        if (assessment.route != ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE) {
            statusView.text = "Статический APK-аудит больше не считает пакет OpenXR-кандидатом. Запуск остановлен."
            return
        }

        val manager = EndXrInputAccessManager(this)
        val client = manager.installedLaunchableClients()
            .firstOrNull { it.packageName == info.packageName }
        updateEndXrPrepStep("input", "Проверяем подпись APK и существующее разрешение ввода…")
        if (client == null) {
            updateEndXrPrepStep(
                "input",
                "Не удалось подтвердить доверенный клиент. Разрешение ввода не будет выдано автоматически.",
                0xFFFFD28A.toInt()
            )
            AlertDialog.Builder(this)
                .setTitle("Нет безопасного IPC-доступа")
                .setMessage(
                    "NextVRera не смог подтвердить подпись установленного приложения «${info.packageName}». " +
                        "Продолжить без передачи ввода EndXR? Сам запуск всё ещё не гарантирует совместимость."
                )
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Запустить без ввода") { _, _ ->
                    requestCameraThenLaunch(
                        PendingEndXrLaunch(info.id, brokerReport, inputIpcGranted = false),
                        launchIntent,
                        assessment
                    )
                }
                .show()
            return
        }

        if (manager.isAuthorized(client)) {
            val activeGrants = manager.reconcileGrants()
            val inputGrantRestored = activeGrants.any { it.packageName == client.packageName }
            val telemetryGrantRestored = manager.isRuntimeTelemetryAuthorized(client)
            if (inputGrantRestored && telemetryGrantRestored) {
                updateEndXrPrepStep(
                    "input",
                    "Доступы восстановлены: controller_state read-only и runtime_event write-only.",
                    0xFF8FE0B5.toInt()
                )
                requestCameraThenLaunch(
                    PendingEndXrLaunch(
                        info.id,
                        brokerReport,
                        inputIpcGranted = true,
                        runtimeTraceGranted = manager.isRuntimeTraceAuthorized(client)
                    ),
                    launchIntent,
                    assessment
                )
                return
            } else if (inputGrantRestored) {
                updateEndXrPrepStep(
                    "input",
                    "Старое согласие покрывает только чтение контроллеров. Для обратной телеметрии нужно отдельное подтверждение.",
                    0xFFFFD28A.toInt()
                )
            }
        }

        updateEndXrPrepStep(
            "input",
            "Ожидает подтверждения доступа к контроллерам и отдельного write-only разрешения для runtime_event.",
            0xFFFFD28A.toInt()
        )
        AlertDialog.Builder(this)
            .setTitle("Разрешить ввод EndXR для игры?")
            .setMessage(
                "Приложение: ${client.label}\nПакет: ${client.packageName}\n\n" +
                    "NextVRera выдаст этому приложению read-only доступ к controller_state, " +
                    "а EndXR получит write-only доступ к отдельному URI runtime_event, чтобы сообщать " +
                    "о xrCreateInstance, xrCreateSession и передаче кадров. Оба доступа ограничены " +
                    "этим пакетом и связаны с подписью APK; их можно отозвать. " +
                    "Это не внедряет Android-кнопки в игру: игре нужно поддерживать OpenXR input или контракт EndXR."
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Разрешить и продолжить") { _, _ ->
                runCatching { manager.authorize(client.packageName) }
                    .onSuccess {
                        updateEndXrPrepStep(
                            "input",
                            "controller_state read-only и runtime_event write-only разрешены этому приложению.",
                            0xFF8FE0B5.toInt()
                        )
                        requestCameraThenLaunch(
                            PendingEndXrLaunch(
                                info.id,
                                brokerReport,
                                inputIpcGranted = true,
                                runtimeTraceGranted = manager.isRuntimeTraceAuthorized(client)
                            ),
                            launchIntent,
                            assessment
                        )
                    }
                    .onFailure { error ->
                        AlertDialog.Builder(this)
                            .setTitle("Не удалось разрешить ввод")
                            .setMessage("${error.message ?: "Android отклонил URI grant."}\n\nЗапустить игру без ввода EndXR?")
                            .setNegativeButton("Отмена", null)
                            .setPositiveButton("Запустить без ввода") { _, _ ->
                                requestCameraThenLaunch(
                                    PendingEndXrLaunch(info.id, brokerReport, inputIpcGranted = false),
                                    launchIntent,
                                    assessment
                                )
                            }
                            .show()
                    }
            }
            .show()
    }

    /**
     * RuntimeBroker selection is ABI-specific. Prefer the installed package's
     * extracted native-library directory (which reflects Android's chosen ABI),
     * then fall back to the APK ABI list ordered by this device's preference.
     */
    private fun runtimeAbiFor(info: ImportedApkInfo): String? =
        RuntimeBrokerAbiSelector.select(
            deviceSupportedAbis = android.os.Build.SUPPORTED_ABIS.toList(),
            apkNativeAbis = info.nativeAbis,
            installedNativeLibraryDir = installedNativeLibraryDirFor(info)
        )

    private fun installedNativeLibraryDirFor(info: ImportedApkInfo): String? {
        if (installedPackageVersionCode(info.packageName) != info.versionCode) return null
        return runCatching {
            packageManager.getApplicationInfo(info.packageName, 0).nativeLibraryDir
        }.getOrNull()
    }

    private fun assessImportedApk(info: ImportedApkInfo): ApkRuntimeAssessment {
        val archive = File(filesDir, "imported-apks/${info.fileName}")
        val missing = info.requiredFeatures
            .filterNot { packageManager.hasSystemFeature(it) }
            .toSet()
        return ApkRuntimeCompatibility.inspect(
            info = info,
            archive = archive,
            deviceApiLevel = android.os.Build.VERSION.SDK_INT,
            supportedAbis = android.os.Build.SUPPORTED_ABIS.toList(),
            missingRequiredFeatures = missing,
            installedNativeLibraryDir = installedNativeLibraryDirFor(info)
        )
    }

    private fun requestCameraThenLaunch(
        pending: PendingEndXrLaunch,
        launchIntent: Intent,
        assessment: ApkRuntimeAssessment
    ) {
        updateEndXrPrepStep("camera", "Проверяем разрешение камеры…")
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startEndXrManagedLaunch(
                pending.copy(cameraPermissionGranted = true),
                launchIntent,
                assessment
            )
        } else {
            pendingCameraLaunch = pending
            endXrCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startEndXrManagedLaunch(
        info: ImportedApkInfo,
        pending: PendingEndXrLaunch
    ) {
        if (!ensureImportedVersionInstalled(info)) return
        val launchIntent = packageManager.getLaunchIntentForPackage(info.packageName)
        if (launchIntent == null) {
            statusView.text = "Не найден launcher Activity для ${info.packageName}."
            return
        }
        startEndXrManagedLaunch(
            pending,
            launchIntent,
            assessImportedApk(info)
        )
    }

    private fun startEndXrManagedLaunch(
        pending: PendingEndXrLaunch,
        launchIntent: Intent,
        assessment: ApkRuntimeAssessment
    ) {
        if (pending.cameraPermissionGranted != true) {
            updateEndXrPrepStep(
                "camera",
                "Разрешение камеры отсутствует. Игра может запуститься без MediaPipe-трекинга.",
                0xFFFFD28A.toInt()
            )
            launchEndXrManagedPackage(
                pending,
                launchIntent,
                assessment,
                trackingStarted = false,
                trackingStatus = "camera permission not granted"
            )
            return
        }

        if (EndXrHandTrackingService.canReuseForGame()) {
            updateEndXrPrepStep("camera", "Сервис трекинга активен; проверяем свежесть последнего кадра.")
            waitForEndXrCameraReady(pending, launchIntent, assessment, attempt = 0)
            return
        }

        updateEndXrPrepStep("camera", "Запускаем foreground-сервис камеры и ждём свежий кадр MediaPipe…")
        val cameraToken = gameCameraScope.beginIfNeeded(
            UUID.randomUUID().toString(), EndXrHandTrackingService.isRunning()
        )
        runCatching {
            ContextCompat.startForegroundService(
                this,
                EndXrHandTrackingService.createGameLaunchIntent(this, cameraToken)
            )
        }.onFailure { error ->
            stopOwnedGameCamera(gameCameraScope.takeOnCancel())
            EndXrHandTrackingService.markStartFailed(
                error.message ?: error.javaClass.simpleName
            )
            launchEndXrManagedPackage(
                pending,
                launchIntent,
                assessment,
                trackingStarted = false,
                trackingStatus = "foreground service start failed: ${error.message ?: error.javaClass.simpleName}"
            )
            return
        }
        waitForEndXrCameraReady(pending, launchIntent, assessment, attempt = 0)
    }

    private fun stopOwnedGameCamera(token: String?) {
        token?.let { EndXrHandTrackingService.stopGameCamera(this, it) }
    }

    private fun waitForEndXrCameraReady(
        pending: PendingEndXrLaunch,
        launchIntent: Intent,
        assessment: ApkRuntimeAssessment,
        attempt: Int
    ) {
        if (isFinishing || isDestroyed || endXrPrepDialog?.isShowing != true) return
        val state = EndXrHandTrackingService.diagnosticState()
        val frameAgeMs = if (EndXrHandTrackingService.latestFrameReceivedAtMs() > 0L) {
            SystemClock.uptimeMillis() - EndXrHandTrackingService.latestFrameReceivedAtMs()
        } else {
            Long.MAX_VALUE
        }
        val frameReady = EndXrHandTrackingService.latestFrame().timestampMs > 0L &&
            frameAgeMs in 0L..1_500L
        if (state == "running" && frameReady) {
            updateEndXrPrepStep(
                "camera",
                "MediaPipe готов · свежий кадр получен (" + frameAgeMs + " мс).",
                0xFF8FE0B5.toInt()
            )
            launchEndXrManagedPackage(
                pending,
                launchIntent,
                assessment,
                trackingStarted = true,
                trackingStatus = "running; fresh MediaPipe frame observed"
            )
            return
        }
        if (state == "error" || state == "stopped" || attempt >= 28) {
            val reason = EndXrHandTrackingService.diagnosticLastError()
            updateEndXrPrepStep(
                "camera",
                "Кадр не получен · state=" + state + " · age_ms=" + frameAgeMs + " · " + reason,
                0xFFFFD28A.toInt()
            )
            launchEndXrManagedPackage(
                pending,
                launchIntent,
                assessment,
                trackingStarted = false,
                trackingStatus = "not ready (state=${state}; frame_age_ms=${frameAgeMs}; error=${reason})"
            )
            return
        }
        updateEndXrPrepStep(
            "camera",
            "Ожидаем свежий кадр MediaPipe… " + (attempt * 250) + " мс; service=" + state
        )
        mainHandler.postDelayed({
            waitForEndXrCameraReady(pending, launchIntent, assessment, attempt + 1)
        }, 250L)
    }

    private fun launchEndXrManagedPackage(
        pending: PendingEndXrLaunch,
        launchIntent: Intent,
        assessment: ApkRuntimeAssessment,
        trackingStarted: Boolean,
        trackingStatus: String
    ) {
        val info = store.getAll().firstOrNull { it.id == pending.infoId }
        if (info == null) {
            stopOwnedGameCamera(gameCameraScope.takeOnCancel())
            statusView.text = "APK удалён из NextVRera; запуск отменён."
            return
        }
        if (!ensureImportedVersionInstalled(info)) {
            stopOwnedGameCamera(gameCameraScope.takeOnCancel())
            return
        }
        verifyInstalledApkForLaunch(info) { identity ->
            if (identity.status == InstalledApkIdentityStatus.DIFFERENT_BASE ||
                identity.status == InstalledApkIdentityStatus.INSTALLATION_CHANGED
            ) {
                endXrPrepDialog?.dismiss()
                showApkIdentityLaunchBlock(
                    info, assessment, pending.brokerReport, identity, pending.inputIpcGranted
                )
                return@verifyInstalledApkForLaunch
            }
            dispatchManagedLaunch(info, pending, launchIntent, assessment, trackingStarted, trackingStatus, identity)
        }
    }

    private fun dispatchManagedLaunch(
        info: ImportedApkInfo,
        pending: PendingEndXrLaunch,
        launchIntent: Intent,
        assessment: ApkRuntimeAssessment,
        trackingStarted: Boolean,
        trackingStatus: String,
        identity: InstalledApkIdentity
    ) {
        val broker = runCatching { AndroidRuntimeBrokerProbe.inspect(this, runtimeAbiFor(info)) }.getOrNull()
        if (broker?.endXrIsLikelySelected != true) {
            stopOwnedGameCamera(gameCameraScope.takeOnCancel())
            statusView.text = "RuntimeBroker больше не подтверждает EndXR. Игра не запущена; повтори preflight."
            Toast.makeText(this, statusView.text, Toast.LENGTH_LONG).show()
            return
        }

        val traceManager = EndXrInputAccessManager(this)
        val traceClient = traceManager.installedLaunchableClient(info.packageName)
        val traceGranted = pending.runtimeTraceGranted &&
            traceClient?.let(traceManager::isRuntimeTraceAuthorized) == true
        pendingRuntimeTraceGranted = traceGranted

        val launchDetails = buildString {
            appendLine()
            appendLine("[NEXTVRERA ENDXR MANAGED LAUNCH]")
            appendLine("loader_predicted_endxr_selected=${broker.endXrIsLikelySelected}")
            appendLine("loader_broker_query_target=${broker.loaderSelectedBroker}")
            appendLine("loader_selected_package=${broker.loaderSelectedRuntimePackage}")
            appendLine("loader_abi=${broker.loaderAbi}")
            appendLine("runtime_trace_granted=$traceGranted")
            appendLine("input_uri_granted=${pending.inputIpcGranted}")
            appendLine("camera_tracking=${if (trackingStarted) "READY" else "NOT_READY"}")
            appendLine("camera_tracking_status=$trackingStatus")
            appendLine("camera_tracking_fps=${EndXrHandTrackingService.diagnosticFps()}")
            appendLine("camera_tracking_state=${EndXrHandTrackingService.diagnosticState()}")
            appendLine("game_xr_runtime_connection_before_launch=NOT_CONFIRMED")
            appendLine("A real game connection still requires evidence from xrCreateInstance/xrCreateSession in that game process.")
        }
        runCatching {
            pendingLaunchTitle = "NextVRera / EndXR · ${info.displayName}"
            runtimeTelemetryCheckGeneration += 1L
            pendingRuntimeTelemetryPackage = info.packageName
            pendingRuntimeTelemetryBaselineSequence =
                readLatestRuntimeTelemetry().map { it?.sequence ?: 0L }.getOrNull()
            pendingLaunchReport = buildLaunchReport(
                info,
                assessment,
                pending.brokerReport,
                launcherActivityFound = true,
                inputIpcGranted = pending.inputIpcGranted,
                launchError = null,
                launchResult = "NextVRera preflight passed; Android accepted startActivity.",
                runtimeTraceGranted = traceGranted,
                installedIdentity = identity
            ) + launchDetails
            updateEndXrPrepStep("launch", "Передаём запрос запуска в Android…")
            startActivity(launchIntent)
            gameCameraScope.gameDispatched()
            pendingLaunchCardInfoId = info.id
            saveLaunchCard(info.id, ApkLaunchCardResult(true, true, pending.inputIpcGranted, null))
            androidLaunchObservation = AndroidLaunchObservation(SystemClock.uptimeMillis())
            updateEndXrPrepStep(
                "launch",
                "Android принял startActivity для " + info.displayName + ".",
                0xFF8FE0B5.toInt()
            )
            updateEndXrPrepStep(
                "capture",
                "Ожидает подтверждения xrCreateInstance, XR-сессии и композиции изображения игры.",
                0xFFFFD28A.toInt()
            )
            endXrPrepDialog?.dismiss()
            val message = if (trackingStarted) {
                "NextVRera подготовила EndXR: runtime-кандидат подтверждён, IPC разрешён, MediaPipe передал свежий кадр. Запрос запуска отправлен; подключение самой игры ещё нужно подтвердить."
            } else {
                "EndXR выбран как кандидат и запуск отправлен, но камера не готова: $trackingStatus"
            }
            statusView.text = message
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }.onFailure { error ->
            stopOwnedGameCamera(gameCameraScope.takeOnCancel())
            updateEndXrPrepStep(
                "launch",
                "Android отклонил запуск: " + (error.message ?: error.javaClass.simpleName),
                0xFFFFD28A.toInt()
            )
            pendingLaunchReport = null
            androidLaunchObservation = null
            pendingLaunchCardInfoId = null
            saveLaunchCard(info.id, ApkLaunchCardResult(true, false, pending.inputIpcGranted, null), refresh = true)
            runtimeTelemetryCheckGeneration += 1L
            pendingRuntimeTelemetryPackage = null
            pendingRuntimeTelemetryBaselineSequence = null
            pendingRuntimeTraceGranted = false
            val report = buildLaunchReport(
                info,
                assessment,
                pending.brokerReport,
                launcherActivityFound = true,
                inputIpcGranted = pending.inputIpcGranted,
                launchError = error.message ?: error.javaClass.simpleName,
                launchResult = "NextVRera preflight passed, but Android rejected startActivity.",
                runtimeTraceGranted = traceGranted,
                installedIdentity = identity
            ) + launchDetails
            statusView.text = "Не удалось запустить ${info.displayName}: ${error.message ?: error.javaClass.simpleName}"
            showLaunchDiagnostic("Ошибка NextVRera / EndXR запуска", report)
        }
    }

    private fun buildLaunchReport(
        info: ImportedApkInfo,
        assessment: ApkRuntimeAssessment,
        brokerReport: String,
        launcherActivityFound: Boolean,
        inputIpcGranted: Boolean,
        launchError: String?,
        launchResult: String,
        runtimeTraceGranted: Boolean = false,
        installedIdentity: InstalledApkIdentity? = null,
        identityBlockedLaunch: Boolean = false
    ): String = buildString {
        appendLine("NextVRera / EndXR — Quest APK launch diagnostic")
        appendLine("Time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        appendLine("Device: ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
        appendLine()
        appendLine("[APK]")
        appendLine("Name: ${info.displayName}")
        appendLine("Package: ${info.packageName}")
        appendLine("Version: ${info.versionName} (${info.versionCode})")
        appendLine("Route: ${assessment.route.label}")
        appendLine("Engine: ${assessment.engine}")
        appendLine("XR markers: ${assessment.xrTechnologies.joinToString().ifBlank { "none detected" }}")
        appendLine("ABI: ${assessment.audit.abiSummary}")
        appendLine()
        appendLine("[STATIC XR ROUTE]")
        appendLine("imported_apk_sha256=${info.sha256.ifBlank { "unknown" }}")
        ApkDevelopmentReportGenerator.appendLaunchRouteEvidence(this, assessment)
        installedIdentity?.appendReport(this)
        appendLine()
        appendLine("[ANDROID LAUNCH]")
        appendLine("Launcher Activity: ${if (launcherActivityFound) "FOUND" else "NOT FOUND"}")
        appendLine("Result: $launchResult")
        appendLine("startActivity error: ${launchError ?: "none"}")
        appendLine()
        appendLine("[ENDXR INPUT / TELEMETRY IPC]")
        appendLine("Read-only controller_state URI grant: ${if (inputIpcGranted) "GRANTED" else "NOT GRANTED"}")
        appendLine("Write-only runtime_event URI grant: ${if (inputIpcGranted) "GRANTED" else "NOT GRANTED"}")
        appendLine("Detailed OpenXR trace consent: ${if (runtimeTraceGranted) "GRANTED" else "NOT GRANTED (separate opt-in)"}")
        appendLine("These scoped grants do not select the OpenXR runtime and do not prove the game consumes controller data.")
        appendLine()
        appendLine("[OPENXR CAPTURE]")
        when {
            identityBlockedLaunch -> appendLine("Status: NOT LAUNCHED (installed APK identity check).")
            inputIpcGranted -> appendLine("Status: awaiting package-scoped EndXR runtime telemetry after the game returns.")
            else -> appendLine("Status: NOT ENABLED — this launch has no package-scoped runtime_event write grant; game-process telemetry cannot be collected.")
        }
        appendLine("Runtime selection, xrCreateInstance, xrCreateSession and successfully composited projection images are tracked as separate evidence levels.")
        appendLine()
        appendLine("[RUNTIMEBROKER / RUNTIME SERVICE]")
        appendLine(brokerReport)
        appendLine()
        appendLine("[COMPATIBILITY DETAILS]")
        assessment.details.forEach { appendLine("- $it") }
        appendLine()
        appendLine("[NEXT STEP]")
        when {
            identityBlockedLaunch -> appendLine(
                "Install the imported APK or import the installed build, then repeat the launch."
            )
            inputIpcGranted -> appendLine(
                "Return from the game to collect its latest EndXR lifecycle events."
            )
            assessment.route == ApkLaunchRoute.OPENXR_RUNTIME_CANDIDATE -> appendLine(
                "Use «Запустить через NextVRera + EndXR» and approve the scoped grants to collect game-process telemetry."
            )
            else -> appendLine(
                "The imported APK does not qualify for the OpenXR preflight. Use the static route findings to identify the required runtime."
            )
        }
    }

    private fun pollRuntimeTelemetryAfterReturn(
        title: String,
        report: String,
        androidEvidence: AndroidLaunchObservation.Evidence?,
        trackerAtReturn: String?,
        expectedPackage: String,
        baselineSequence: Long?,
        generation: Long,
        attempt: Int
    ) {
        if (isFinishing || isDestroyed || generation != runtimeTelemetryCheckGeneration) return

        val readResult = readLatestRuntimeTelemetry()
        val telemetry = readResult.getOrNull()
        val lifecycle = telemetry?.takeIf { it.callerPackage == expectedPackage }
        val trace = if (pendingRuntimeTraceGranted && baselineSequence != null) {
            EndXrRuntimeTraceJournal.filterByCallerPackage(
                telemetry?.traceJsonLines, expectedPackage, baselineSequence
            )
        } else {
            ""
        }
        val capture = EndXrLaunchCapture.classify(
            baselineSequence = baselineSequence,
            telemetryAvailable = readResult.isSuccess,
            hasNewTrace = trace.isNotBlank(),
            matchingLifecycleSequence = lifecycle?.lifecycleSequence ?: 0L,
            instanceCreationSequence = lifecycle?.instanceCreationSequence ?: 0L,
            sessionSeen = lifecycle?.sessionSeen == true,
            sessionEverRunning = lifecycle?.sessionEverRunning == true,
            frameCount = lifecycle?.frameCount ?: 0L
        )
        if (capture != EndXrLaunchCapture.PROJECTION_COMPOSITED &&
            capture != EndXrLaunchCapture.BASELINE_UNAVAILABLE && attempt < 8
        ) {
            statusView.text =
                "Ожидаем финальные события EndXR… ${(attempt + 1) * 250} мс"
            mainHandler.postDelayed({
                pollRuntimeTelemetryAfterReturn(
                    title,
                    report,
                    androidEvidence,
                    trackerAtReturn,
                    expectedPackage,
                    baselineSequence,
                    generation,
                    attempt + 1
                )
            }, 250L)
            return
        }

        val telemetryReport = buildRuntimeTelemetryReturnReport(
            expectedPackage,
            baselineSequence,
            lifecycle,
            capture,
            trace,
            traceConsentGranted = pendingRuntimeTraceGranted,
            trackerAtReturn = trackerAtReturn
        )
        pendingLaunchCardInfoId?.let { id ->
            ApkLaunchCardResult.decode(lastLaunchCards.getString(id, null))?.let { current ->
                if (current.managed && current.accepted) {
                    saveLaunchCard(id, current.copy(capture = capture), refresh = true)
                }
            }
        }
        pendingLaunchCardInfoId = null
        showLaunchDiagnostic(title, report + telemetryReport, capture, trace, androidEvidence)
        pendingRuntimeTelemetryPackage = null
        pendingRuntimeTelemetryBaselineSequence = null
        pendingRuntimeTraceGranted = false
    }

    private fun saveLaunchCard(id: String, result: ApkLaunchCardResult, refresh: Boolean = false) {
        lastLaunchCards.edit().putString(id, result.encode()).apply()
        if (refresh) renderEntries()
    }

    private fun showLaunchCardSummary(info: ImportedApkInfo, result: ApkLaunchCardResult) {
        val summary = result.lines().joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle("Последняя попытка · ${info.displayName}")
            .setMessage(summary)
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Скопировать итог") { _, _ ->
                copyDevelopmentReport("NextVRera · итог запуска", summary, "Краткий итог скопирован.")
            }
            .show()
    }

    private fun readLatestRuntimeTelemetry(): Result<RuntimeTelemetrySnapshot?> {
        val uri = Uri.parse(EndXrRuntimeEventContentProvider.CONTENT_URI)
        return runCatching {
            val cursor = checkNotNull(contentResolver.query(
                uri,
                arrayOf(
                    "sequence",
                    "event_name",
                    "event_elapsed_realtime_nanos",
                    "caller_package",
                    "runtime_pid",
                    "instance_id",
                    "session_id",
                    "session_running",
                    "session_seen",
                    "session_ever_running",
                    "frame_count",
                    "trace_jsonl",
                    "lifecycle_sequence",
                    "instance_creation_sequence"
                ),
                null,
                null,
                null
            )) { "EndXR telemetry provider returned no cursor." }
            cursor.use {
                if (!cursor.moveToFirst()) return@use null
                RuntimeTelemetrySnapshot(
                    sequence = cursor.getLong(0),
                    eventName = cursor.getString(1).orEmpty(),
                    eventElapsedRealtimeNanos = cursor.getLong(2),
                    callerPackage = cursor.getString(3).orEmpty(),
                    runtimePid = cursor.getInt(4),
                    instanceId = cursor.getString(5).orEmpty(),
                    sessionId = cursor.getString(6).orEmpty(),
                    sessionRunning = cursor.getInt(7) != 0,
                    sessionSeen = cursor.getInt(8) != 0,
                    sessionEverRunning = cursor.getInt(9) != 0,
                    frameCount = cursor.getLong(10),
                    traceJsonLines = cursor.getString(11).orEmpty(),
                    lifecycleSequence = cursor.getLong(12),
                    instanceCreationSequence = cursor.getLong(13)
                )
            }
        }
    }

    private fun buildRuntimeTelemetryReturnReport(
        expectedPackage: String,
        baselineSequence: Long?,
        telemetry: RuntimeTelemetrySnapshot?,
        capture: EndXrLaunchCapture,
        trace: String,
        traceConsentGranted: Boolean,
        trackerAtReturn: String?
    ): String = buildString {
        appendLine()
        appendLine("[ENDXR RUNTIME TELEMETRY]")
        appendLine("endxr_capture_status=${if (capture.level > 0) "CAUGHT" else "NOT_CONFIRMED"}")
        appendLine("endxr_capture_stage=${capture.name}")
        appendLine("Expected game package: $expectedPackage")
        appendLine("Baseline sequence before launch: ${baselineSequence ?: "unavailable"}")
        if (capture.level > 0 && telemetry != null) {
            appendLine("Runtime process PID: ${telemetry.runtimePid}")
            appendLine("Last lifecycle event: ${telemetry.eventName}")
            val eventAgeMs = (
                SystemClock.elapsedRealtimeNanos() - telemetry.eventElapsedRealtimeNanos
            ).coerceAtLeast(0L) / 1_000_000L
            appendLine("Age of last runtime event: $eventAgeMs ms")
            appendLine("Instance created during this launch: true")
            appendLine("Session created during this launch: ${telemetry.sessionSeen}")
            appendLine("Session began during this launch: ${telemetry.sessionEverRunning}")
            appendLine("Session state at last event: ${if (telemetry.sessionRunning) "RUNNING" else "NOT RUNNING"}")
            appendLine("Successfully composited game projection frames: ${telemetry.frameCount}")
            appendLine("Runtime instance id: ${telemetry.instanceId}")
            appendLine("Runtime session id: ${telemetry.sessionId.ifBlank { "none" }}")
        } else {
            appendLine(
                when (capture) {
                    EndXrLaunchCapture.BASELINE_UNAVAILABLE ->
                        "Telemetry could not be read before launch. New game activity cannot be attributed to this attempt."
                    EndXrLaunchCapture.TELEMETRY_UNAVAILABLE ->
                        "The telemetry provider could not be read after launch."
                    EndXrLaunchCapture.TRACE_ONLY ->
                        "The game sent fresh detailed trace events. No new lifecycle event was confirmed."
                    EndXrLaunchCapture.EXISTING_INSTANCE_ACTIVITY ->
                        "The game sent a fresh lifecycle event for a previously observed instance."
                    else -> "No new authorized EndXR event was received from this package."
                }
            )
        }

        appendLine()
        if (traceConsentGranted) {
            appendLine("[HAND TRACKER AT RETURN]")
            appendLine(trackerAtReturn ?: "Not captured at return.")
        }
        appendLine("[ENDXR LOW-LEVEL TRACE]")
        when {
            !traceConsentGranted -> appendLine("Status: NOT ENABLED (separate opt-in)")
            baselineSequence == null -> appendLine("Status: LAUNCH BASELINE UNAVAILABLE")
            trace.isBlank() -> appendLine("Status: NO NEW TRACE FOR THIS PACKAGE")
            else -> append(EndXrRuntimeTraceJournal.formatText(
                expectedPackage,
                telemetry?.runtimePid?.takeIf { capture.level > 0 },
                EndXrRuntimeTraceJournal.count(trace),
                EndXrRuntimeTraceJournal.firstFailureStage(trace),
                EndXrRuntimeTraceJournal.lastSuccessfulStage(trace),
                trace
            ))
        }
    }

    private fun showLaunchDiagnostic(
        title: String,
        report: String,
        capture: EndXrLaunchCapture? = null,
        traceJsonLines: String = "",
        androidEvidence: AndroidLaunchObservation.Evidence? = null
    ) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val runtimeCaptureLevel = capture?.level ?: 0
        val captureHeader = when (runtimeCaptureLevel) {
            3 -> "ENDXR RUNTIME: ИЗОБРАЖЕНИЕ ИГРЫ СКОМПОЗИРОВАНО"
            2 -> "ENDXR RUNTIME: XR-СЕССИЯ СОЗДАНА"
            1 -> "ENDXR RUNTIME: xrCreateInstance ПОДТВЕРЖДЁН"
            else -> "OPENXR-ПЕРЕХВАТ: НЕ ПОДТВЕРЖДЁН"
        }
        val captureColor = when (runtimeCaptureLevel) {
            0 -> 0xFFFFD28A.toInt()
            1 -> 0xFFFFD28A.toInt()
            else -> 0xFF8FE0B5.toInt()
        }
        val captureExplanation = when (runtimeCaptureLevel) {
            3 -> "EndXR получил событие из процесса игры, увидел создание XR-сессии и успешно скомпозировал projection layer игры. Число подтверждённых изображений указано ниже."
            2 -> "EndXR получил xrCreateInstance и xrCreateSession из процесса игры, но ещё не подтвердил композицию изображения игры."
            1 -> "Процесс игры действительно вызвал xrCreateInstance в EndXR, однако создание XR-сессии пока не подтверждено."
            else -> when (capture) {
                EndXrLaunchCapture.TRACE_ONLY ->
                    "Получена трассировка процесса игры. Новый XR-инстанс ещё не подтверждён."
                EndXrLaunchCapture.EXISTING_INSTANCE_ACTIVITY ->
                    "Игра прислала событие уже известного XR-инстанса."
                EndXrLaunchCapture.BASELINE_UNAVAILABLE, EndXrLaunchCapture.TELEMETRY_UNAVAILABLE ->
                    "Данные EndXR для этой попытки прочитать не удалось."
                else -> "NextVRera не получила новое событие xrCreateInstance от выбранной игры."
            }
        }
        content.addView(text(
            captureHeader,
            13f,
            captureColor,
            Typeface.BOLD
        ).apply { setPadding(0, 0, 0, dp(8)) })
        content.addView(text(
            captureExplanation,
            12f, 0xFFD0D7E2.toInt()
        ).apply { setPadding(0, 0, 0, dp(10)) })
        androidEvidence?.let { evidence ->
            content.addView(text("ПЕРЕХОД МЕЖДУ ПРИЛОЖЕНИЯМИ", 12f, Color.WHITE, Typeface.BOLD))
            content.addView(text(evidence.displayText(), 12f, 0xFFD0D7E2.toInt()).apply {
                setPadding(0, dp(4), 0, dp(10))
            })
        }
        content.addView(text(report, 10f, 0xFFB8C2D0.toInt()))
        val scroll = ScrollView(this).apply { addView(content); isFillViewport = true }
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Копировать лог", null)
            .setNegativeButton("Сохранить ZIP", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                if (launchDiagnosticExport.pending != null) return@setOnClickListener
                launchDiagnosticExport.pending = LaunchDiagnosticArchive(report, traceJsonLines)
                val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                runCatching { launchZipDestination.launch("NextVRera-launch-$timestamp.zip") }
                    .onFailure {
                        launchDiagnosticExport.pending = null
                        Toast.makeText(this, "Не удалось открыть выбор файла для ZIP.", Toast.LENGTH_LONG).show()
                    }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("NextVRera OpenXR launch log", report))
                Toast.makeText(this, "Лог скопирован. Вставь его сюда.", Toast.LENGTH_LONG).show()
            }
        }
        dialog.setOnDismissListener {
            // When APK management was opened from the Shell, the game returns to this
            // Activity first. After the launch report is dismissed, reveal the Shell.
            if (returnToShellAfterLaunchReport && !isFinishing && !isDestroyed) {
                finish()
            }
        }
        dialog.show()
    }

    private fun readInstalledPackage(packageName: String): PackageInfo? = runCatching {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        }
    }.getOrNull()

    private fun installedPackageVersionCode(packageName: String): Long? =
        readInstalledPackage(packageName)?.longVersionCode

    private fun installedApkFiles(packageName: String): InstalledApkFiles? {
        val installed = readInstalledPackage(packageName) ?: return null
        val app = installed.applicationInfo ?: return null
        return InstalledApkFiles(
            versionCode = installed.longVersionCode,
            lastUpdateTime = installed.lastUpdateTime,
            basePath = app.sourceDir.orEmpty(),
            splitPaths = app.splitSourceDirs.orEmpty().sorted()
        )
    }

    private fun verifyInstalledApkForLaunch(
        info: ImportedApkInfo,
        onChecked: (InstalledApkIdentity) -> Unit
    ) {
        val generation = ++launchVerificationGeneration
        val installed = installedApkFiles(info.packageName)
        if (installed == null || installed.versionCode != info.versionCode) {
            onChecked(InstalledApkIdentity(InstalledApkIdentityStatus.INSTALLATION_CHANGED))
            return
        }

        statusView.text = "Сверяем APK, установленный Android…"
        updateEndXrPrepStep("apk", "Сверяем SHA-256 импортированного APK и установленного base APK…")
        importExecutor.execute {
            val imported = File(filesDir, "imported-apks/${info.fileName}")
            val checked = InstalledApkIdentity.compare(imported, info.sha256, installed)
            runOnUiThread {
                if (generation != launchVerificationGeneration || isFinishing || isDestroyed) return@runOnUiThread
                if (store.getAll().none { it.id == info.id }) {
                    statusView.text = "APK удалён из NextVRera; запуск отменён."
                    return@runOnUiThread
                }
                onChecked(checked.afterInstallationCheck(installed, installedApkFiles(info.packageName)))
            }
        }
    }

    private fun showApkIdentityLaunchBlock(
        info: ImportedApkInfo,
        assessment: ApkRuntimeAssessment,
        brokerReport: String,
        identity: InstalledApkIdentity,
        inputIpcGranted: Boolean = false
    ) {
        val reason = when (identity.status) {
            InstalledApkIdentityStatus.DIFFERENT_BASE ->
                "Установленный base APK отличается от импортированного, хотя номер версии совпадает."
            else -> "Android изменил установленный пакет во время подготовки запуска."
        }
        statusView.text = reason
        showLaunchDiagnostic(
            "Запуск остановлен",
            buildLaunchReport(
                info,
                assessment,
                brokerReport,
                launcherActivityFound = true,
                inputIpcGranted = inputIpcGranted,
                launchError = null,
                launchResult = reason,
                installedIdentity = identity,
                identityBlockedLaunch = true
            )
        )
    }

    private fun ensureImportedVersionInstalled(info: ImportedApkInfo): Boolean {
        val installedVersionCode = installedPackageVersionCode(info.packageName)
        if (classifyImportedApkInstall(info.versionCode, installedVersionCode) ==
            ImportedApkInstallMatch.MATCHES_IMPORTED_VERSION
        ) return true

        val message = when {
            installedVersionCode == null ->
                "Файл «${info.originalName}» пока только импортирован в библиотеку NextVRera. Это ещё не установка игры. Сначала передай APK системному установщику Android и заверши установку."
            else ->
                "В Android установлена версия $installedVersionCode, а импортирована версия ${info.versionCode}. Кнопка запуска относится к установленному приложению, поэтому NextVRera остановит запуск, пока версии не совпадут."
        }
        AlertDialog.Builder(this)
            .setTitle(if (installedVersionCode == null) "Игра ещё не установлена" else "Версии APK не совпадают")
            .setMessage(message)
            .setNegativeButton("Закрыть", null)
            .setPositiveButton("Установить импортированный APK") { _, _ -> installOnAndroid(info) }
            .show()
        return false
    }

    private fun installOnAndroid(info: ImportedApkInfo) {
        val archive = File(filesDir, "imported-apks/${info.fileName}")
        if (!archive.isFile || archive.length() == 0L) {
            statusView.text = "Файл APK не найден. Импортируй его заново."
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            awaitingInstallPermissionForInfoId = info.id
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
            }.onFailure {
                awaitingInstallPermissionForInfoId = null
                statusView.text = "Открой настройки Android и разреши установку приложений для QuestPhoneXR."
            }
            Toast.makeText(
                this,
                "Разреши установку из QuestPhoneXR, затем снова нажми «Установить на Android».",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        runCatching {
            val contentUri = FileProvider.getUriForFile(
                this,
                "$packageName.fileprovider",
                archive
            )
            val installIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(Intent.EXTRA_RETURN_RESULT, true)
            }
            pendingInstallResultInfoId = info.id
            packageInstallResult.launch(installIntent)
            statusView.text = "Системный установщик открыт: ${info.displayName}. После завершения NextVRera проверит установленную версию."
        }.onFailure { error ->
            pendingInstallResultInfoId = null
            statusView.text = "Не удалось открыть системный установщик: ${error.message ?: "ошибка"}"
        }
    }

    private fun developmentReportContext(
        info: ImportedApkInfo,
        assessment: ApkRuntimeAssessment
    ): ApkDevelopmentReportContext {
        val installedVersionCode = installedPackageVersionCode(info.packageName)
        val runtimePermissionStates = ApkPermissionDiagnostics.runtimePermissions(info.requestedPermissions)
            .associateWith { permission ->
                if (installedVersionCode != info.versionCode) {
                    null
                } else {
                    packageManager.checkPermission(permission, info.packageName) ==
                        PackageManager.PERMISSION_GRANTED
                }
            }
        return ApkDevelopmentReportContext(
            info = info,
            assessment = assessment,
            deviceModel = android.os.Build.MODEL.orEmpty().ifBlank { "неизвестно" },
            androidRelease = android.os.Build.VERSION.RELEASE.orEmpty().ifBlank { "неизвестно" },
            deviceApiLevel = android.os.Build.VERSION.SDK_INT,
            supportedAbis = android.os.Build.SUPPORTED_ABIS.toList(),
            installedVersionCode = installedVersionCode,
            runtimePermissionStates = runtimePermissionStates
        )
    }

    private fun copyDevelopmentReport(
        label: String,
        report: String,
        successMessage: String
    ) {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, report))
        Toast.makeText(this, successMessage, Toast.LENGTH_SHORT).show()
    }

    private fun addPermissionDiagnostics(
        card: LinearLayout,
        info: ImportedApkInfo,
        installed: Boolean
    ) {
        val runtimePermissions = ApkPermissionDiagnostics.runtimePermissions(info.requestedPermissions)
        val vendorPermissions = ApkPermissionDiagnostics.vendorPermissions(info.requestedPermissions)
        if (runtimePermissions.isNotEmpty()) {
            card.addView(text(
                "Android runtime-разрешения:",
                11f, 0xFFB8C7DB.toInt(), Typeface.BOLD
            ).apply { setPadding(0, dp(7), 0, dp(2)) })
            runtimePermissions.forEach { permission ->
                val granted = installed && packageManager.checkPermission(permission, info.packageName) ==
                    PackageManager.PERMISSION_GRANTED
                val state = when {
                    !installed -> "не установлено — состояние неизвестно"
                    granted -> "разрешено"
                    else -> "не разрешено / ещё не запрошено"
                }
                card.addView(text(
                    "• $permission — $state",
                    11f, if (granted) 0xFF8FE0B5.toInt() else 0xFFFFD28A.toInt()
                ).apply { setPadding(dp(4), dp(2), 0, 0) })
            }
            if (installed && runtimePermissions.any {
                    packageManager.checkPermission(it, info.packageName) != PackageManager.PERMISSION_GRANTED
                }
            ) {
                card.addView(button("Открыть настройки разрешений игры").apply {
                    setOnClickListener { openInstalledAppSettings(info.packageName) }
                })
                card.addView(text(
                    "Системный диалог должен запросить сама игра. NextVRera не может запросить runtime-разрешение от имени другого пакета. Если окно не появляется, проверь состояние здесь и в настройках Android.",
                    10f, 0xFFFFD28A.toInt()
                ))
            }
        }
        if (vendorPermissions.isNotEmpty()) {
            card.addView(text(
                "Meta / Oculus / Quest / Samsung permissions:",
                11f, 0xFFFFD28A.toInt(), Typeface.BOLD
            ).apply { setPadding(0, dp(7), 0, dp(2)) })
            vendorPermissions.forEach { permission ->
                card.addView(text("• $permission", 10f, 0xFFB8C7DB.toInt())
                    .apply { setPadding(dp(4), dp(2), 0, 0) })
            }
            card.addView(text(
                "Vendor-разрешение может быть signature/privileged и требовать системного Quest/Meta/Samsung компонента. Для него Android не обязан показывать обычное окно «Разрешить», и настройки телефона не могут выдать его произвольному приложению.",
                10f, 0xFFFFD28A.toInt()
            ))
        }
    }

    private fun openInstalledAppSettings(packageName: String) {
        runCatching {
            startActivity(Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            ))
        }.onFailure { error ->
            Toast.makeText(this, "Не удалось открыть настройки приложения: ${error.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun addAuditLine(container: LinearLayout, label: String, value: String) {
        container.addView(text(
            "$label: $value",
            11f,
            0xFF9FB7D1.toInt()
        ).apply { setPadding(0, dp(4), 0, 0) })
    }

    private fun addAuditLine(container: LinearLayout, label: String, values: List<String>) {
        val visible = values.take(6)
        val suffix = if (values.size > visible.size) " и ещё ${values.size - visible.size}" else ""
        addAuditLine(container, label, visible.joinToString() + suffix)
    }

    private fun formatSize(bytes: Long): String =
        String.format(Locale.getDefault(), "%.1f МБ", bytes / (1024f * 1024f))

    private fun button(label: String): Button = Button(this).apply {
        text = label
        isAllCaps = false
        applyNextVreraStyle(nextVreraToneFor(label))
    }

    private fun text(
        value: String,
        sizeSp: Float,
        color: Int,
        style: Int = Typeface.NORMAL
    ): TextView = TextView(this).apply {
        text = value
        textSize = sizeSp
        setTextColor(color)
        typeface = Typeface.create("sans-serif", style)
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_RETURN_TO_SHELL =
            "com.noyclic.questphonexr.extra.RETURN_TO_SHELL"
    }
}
