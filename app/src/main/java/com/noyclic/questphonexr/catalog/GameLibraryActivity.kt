package com.noyclic.questphonexr.catalog

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.noyclic.questphonexr.MainActivity
import com.noyclic.questphonexr.R
import com.noyclic.questphonexr.vr.PhoneVrPreviewActivity
import com.noyclic.questphonexr.ui.applyNextVreraStyle
import com.noyclic.questphonexr.ui.nextVreraToneFor
import com.noyclic.questphonexr.sandbox.SandboxActivity
import com.noyclic.questphonexr.diagnostics.CrashReportStore
import com.noyclic.questphonexr.diagnostics.CrashReportFormatter
import com.noyclic.questphonexr.performance.OpenGlesEglProbe
import com.noyclic.questphonexr.performance.AndroidDeviceCompatibilityProbe
import com.noyclic.questphonexr.performance.DeviceCompatibilityReport
import com.noyclic.questphonexr.performance.NativeVulkanProbe
import com.noyclic.questphonexr.runtime.EndXrRuntimeReadiness
import com.noyclic.questphonexr.runtime.AndroidRuntimeBrokerProbe
import com.noyclic.questphonexr.runtime.AndroidRuntimeBrokerContract
import com.noyclic.questphonexr.runtime.RuntimeCapabilityState
import com.noyclic.questphonexr.runtime.EndXrInputAccessManager
import com.noyclic.questphonexr.runtime.EndXrGameSessionMonitor
import com.noyclic.questphonexr.runtime.EndXrGameSessionReadResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class GameLibraryActivity : ComponentActivity() {
    private lateinit var cardsContainer: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var reportStore: GameTestReportStore
    private lateinit var deviceCompatibilityStatusView: TextView
    private lateinit var gameSessionStatusView: TextView
    private val currentDevice by lazy { DeviceFingerprint.current() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reportStore = SharedPreferencesGameTestReportStore(this)
        buildScreen()
        renderGames()
        refreshDeviceCompatibility()
        window.decorView.post {
            val crashReports = CrashReportStore(this)
            if (crashReports.shouldPromptForPendingReport()) {
                crashReports.markPrompted()
                showCrashReportDialog()
            }
        }
    }


    override fun onResume() {
        super.onResume()
        refreshGameSessionStatus()
    }

    private fun refreshGameSessionStatus() {
        if (!::gameSessionStatusView.isInitialized) return
        when (val result = EndXrGameSessionMonitor.read(this)) {
            EndXrGameSessionReadResult.NoEvents -> {
                gameSessionStatusView.text =
                    "Пока нет событий от Quest APK. Импортируй установленную игру и выбери «Запустить через NextVRera + EndXR». " +
                    "Обычный Android-запуск не выдаёт игре разрешение на ввод/телеметрию автоматически."
                gameSessionStatusView.setTextColor(0xFFB8C2D0.toInt())
            }
            is EndXrGameSessionReadResult.Unavailable -> {
                gameSessionStatusView.text = "Не удалось прочитать состояние EndXR: " + result.reason
                gameSessionStatusView.setTextColor(0xFFFFD28A.toInt())
            }
            is EndXrGameSessionReadResult.Available -> {
                val snapshot = result.snapshot
                val age = if (snapshot.eventAgeMillis < 1_000L) {
                    "только что"
                } else {
                    "${snapshot.eventAgeMillis / 1_000L} сек. назад"
                }
                val phaseColor = when (snapshot.phase) {
                    com.noyclic.questphonexr.runtime.EndXrGameSessionPhase.FRAMES_COMPOSITED -> 0xFF8FE0B5.toInt()
                    com.noyclic.questphonexr.runtime.EndXrGameSessionPhase.FRAME_FLOW_STALE,
                    com.noyclic.questphonexr.runtime.EndXrGameSessionPhase.WAITING_FOR_FIRST_FRAME_STALE -> 0xFFFF9696.toInt()
                    com.noyclic.questphonexr.runtime.EndXrGameSessionPhase.NO_GAME_EVENTS -> 0xFFB8C2D0.toInt()
                    else -> 0xFFFFD28A.toInt()
                }
                gameSessionStatusView.text = buildString {
                    append(snapshot.phase.label).append('\n')
                    append("Игра: ").append(snapshot.callerPackage ?: "пакет не определён").append('\n')
                    append("XR: instance=").append(if (snapshot.instanceCreated) "active" else if (snapshot.instanceSeen) "closed" else "not seen")
                    append(" · session=").append(if (snapshot.sessionRunning) "running" else if (snapshot.sessionCreated) "ready" else "inactive").append('\n')
                    append("Успешные композиции кадров: ").append(snapshot.compositedFrameCount).append('\n')
                    append("Последнее событие: ").append(snapshot.lastEvent ?: "unknown").append(" · ").append(age).append('\n')
                    append("Runtime PID: ").append(snapshot.runtimePid)
                    snapshot.firstFailureStage?.let { append('\n').append("Первая ошибка трассы: ").append(it) }
                    snapshot.lastSuccessfulStage?.let { append('\n').append("Последняя успешная стадия трассы: ").append(it) }
                    append('\n').append("Важно: xrEndFrame/blit подтверждает композицию в EGL-поверхность игры, но не доказывает физический вывод на дисплей или корректную стереокартинку.")
                }
                gameSessionStatusView.setTextColor(phaseColor)
            }
        }
    }

    private fun refreshDeviceCompatibility(showDetails: Boolean = false) {
        if (!::deviceCompatibilityStatusView.isInitialized) return
        val report = runCatching { AndroidDeviceCompatibilityProbe.inspect(this) }
            .getOrElse {
                deviceCompatibilityStatusView.text = "Не удалось прочитать характеристики устройства: " +
                    (it.message ?: "неизвестная ошибка")
                deviceCompatibilityStatusView.setTextColor(0xFFFF9696.toInt())
                return
            }

        val levelColor = when (report.level) {
            com.noyclic.questphonexr.performance.DeviceCompatibilityLevel.SUITABLE -> 0xFF8FE0B5.toInt()
            com.noyclic.questphonexr.performance.DeviceCompatibilityLevel.LIMITED -> 0xFFFFD28A.toInt()
            com.noyclic.questphonexr.performance.DeviceCompatibilityLevel.NOT_RECOMMENDED -> 0xFFFFB36B.toInt()
            com.noyclic.questphonexr.performance.DeviceCompatibilityLevel.XR_TRACKING_UNSUPPORTED -> 0xFFFF9696.toInt()
        }
        deviceCompatibilityStatusView.text = report.level.label + "\n" + report.summary
        deviceCompatibilityStatusView.setTextColor(levelColor)

        if (showDetails) showDeviceCompatibilityDetails(report)
    }

    private fun showRuntimeReadinessDialog() {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        body.addView(text(
            "ANDROID RUNTIME SERVICE / BROKER DISCOVERY",
            12f,
            0xFF8FD3B5.toInt(),
            Typeface.BOLD
        ).apply { setPadding(0, dp(10), 0, dp(4)) })
        val brokerReport = AndroidRuntimeBrokerProbe.inspect(this)
        body.addView(text(
            brokerReport.toDisplayText(),
            10f,
            0xFFB8C2D0.toInt()
        ))
        body.addView(text(
            EndXrRuntimeReadiness.OPEN_XR_GAME_WARNING,
            11f,
            0xFFFFD28A.toInt()
        ).apply {
            background = rounded(0xFF29251D.toInt(), dp(9).toFloat())
            setPadding(dp(10), dp(9), dp(10), dp(9))
        })
        body.addView(text(
            "CAPABILITIES",
            12f,
            0xFF8FD3B5.toInt(),
            Typeface.BOLD
        ).apply { setPadding(0, dp(12), 0, dp(4)) })
        EndXrRuntimeReadiness.capabilities.forEach { capability ->
            val color = when (capability.state) {
                RuntimeCapabilityState.VERIFIED_IN_PROCESS -> 0xFF8FE0B5.toInt()
                RuntimeCapabilityState.PARTIAL -> 0xFF9BC7F5.toInt()
                RuntimeCapabilityState.NOT_IMPLEMENTED -> 0xFFFFD28A.toInt()
                RuntimeCapabilityState.NOT_VERIFIED -> 0xFFB8C2D0.toInt()
            }
            body.addView(text(
                capability.title + " · " + capability.state.label,
                12f,
                color,
                Typeface.BOLD
            ).apply { setPadding(0, dp(8), 0, dp(3)) })
            body.addView(text(capability.details, 11f, 0xFFD0D7E2.toInt()))
        }
        body.addView(text(
            "Для выбора EndXR как активного runtime нужен официальный Khronos OpenXR Runtime Broker. " +
                "Если он не установлен, кнопка откроет его страницу в Google Play.",
            10f,
            0xFFB8C2D0.toInt()
        ).apply { setPadding(0, dp(12), 0, dp(6)) })
        body.addView(text(
            "В открывшемся Runtime Broker выбери «EndXR OpenXR Runtime» и сделай его активным. " +
                "После этого вернись в QuestPhoneXR и запусти отдельную проверку: она проверит не только создание OpenXR instance, но и GLES session, swapchain и один кадр.",
            10f,
            0xFFB8C2D0.toInt()
        ).apply { setPadding(0, dp(8), 0, dp(6)) })
        body.addView(button("Открыть / установить OpenXR Runtime Broker").apply {
            setOnClickListener { openRuntimeBroker() }
        })
        body.addView(button("Запустить внешний OpenXR тест").apply {
            setOnClickListener { launchExternalRuntimeProbe() }
        })
        body.addView(button("Управление доступом к вводу").apply {
            setOnClickListener { showInputAccessDialog() }
        })

        val scroll = ScrollView(this).apply {
            addView(body)
            isFillViewport = true
        }
        AlertDialog.Builder(this)
            .setTitle("Возможности EndXR")
            .setView(scroll)
            .setPositiveButton("Закрыть", null)
            .show()
    }

    private fun launchExternalRuntimeProbe() {
        val probePackage = "com.noyclic.xrclientprobe"
        val launchIntent = packageManager.getLaunchIntentForPackage(probePackage)
        if (launchIntent == null) {
            Toast.makeText(
                this,
                "Сначала установи QuestPhoneXR-external-client-probe-apk из GitHub Actions.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        runCatching { startActivity(launchIntent) }.onFailure { error ->
            Toast.makeText(
                this,
                "Не удалось запустить внешний OpenXR тест: ${error.message ?: "приложение недоступно"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }


    private fun showInputAccessDialog() {
        val manager = EndXrInputAccessManager(this)
        val candidates = manager.installedLaunchableClients()
        if (candidates.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Доступ к вводу EndXR")
                .setMessage(
                    "Не найдено установленных пользовательских приложений с ярлыком запуска. " +
                        "Сначала установи игру на телефон, затем открой это меню снова."
                )
                .setPositiveButton("Закрыть", null)
                .show()
            return
        }

        val labels = candidates.map { client ->
            val inputGranted = manager.isAuthorized(client)
            val telemetryGranted = manager.isRuntimeTelemetryAuthorized(client)
            val traceGranted = manager.isRuntimeTraceAuthorized(client)
            val frameSignalGranted = traceGranted && manager.isRuntimeFrameSignalAuthorized(client)
            val state = when {
                inputGranted && frameSignalGranted -> " · ВВОД + ТРАССИРОВКА + ДИАГНОСТИКА ИЗОБРАЖЕНИЯ"
                inputGranted && traceGranted -> " · ВВОД + ПОДРОБНАЯ ТРАССИРОВКА"
                inputGranted && telemetryGranted -> " · ВВОД + ЖИЗНЕННЫЙ ЦИКЛ (НУЖНО ПОДТВЕРДИТЬ TRACE)"
                inputGranted -> " · ТОЛЬКО ВВОД"
                else -> ""
            }
            client.label + " · " + client.packageName + state
        }
        AlertDialog.Builder(this)
            .setTitle("Доступ EndXR: ввод и телеметрия")
            .setItems(labels.toTypedArray()) { _, index ->
                val selected = candidates[index]
                val inputGranted = manager.isAuthorized(selected)
                val telemetryGranted = manager.isRuntimeTelemetryAuthorized(selected)
                val traceGranted = manager.isRuntimeTraceAuthorized(selected)
                when {
                    inputGranted && telemetryGranted && traceGranted ->
                        if (manager.isRuntimeFrameSignalAuthorized(selected)) {
                            confirmRevokeInputAccess(manager, selected)
                        } else {
                            showRuntimeTraceOptions(manager, selected)
                        }
                    inputGranted && telemetryGranted ->
                        confirmGrantRuntimeTraceAccess(manager, selected)
                    else -> confirmGrantInputAndTelemetryAccess(manager, selected)
                }
            }
            .setPositiveButton("Готово", null)
            .show()
    }

    private fun confirmGrantInputAndTelemetryAccess(
        manager: EndXrInputAccessManager,
        client: com.noyclic.questphonexr.runtime.EndXrInputClient
    ) {
        val inputAlreadyGranted = manager.isAuthorized(client)
        val message = buildString {
            append("Приложение: ").append(client.label).append('\n')
            append("Пакет: ").append(client.packageName).append("\n\n")
            append("NextVRera запросит доступы только для этого пакета и его текущей подписи:\n")
            append("• READ controller_state — кнопки/оси контроллеров, ориентация телефона и приблизительные позы ладоней.\n")
            append("• WRITE runtime_event — только события жизненного цикла: xrCreateInstance, xrCreateSession, xrBeginSession и успешная композиция кадров.\n")
            append("• Подробная трассировка OpenXR — отдельное необязательное разрешение, которое можно включить следующим отдельным подтверждением.\n\n")
            if (inputAlreadyGranted) {
                append("Текущий доступ к чтению ввода сохранится. ")
            }
            append("Обычные Android-кнопки в игру не внедряются: игра должна поддерживать OpenXR input или контракт EndXR. ")
            append("Разрешения привязаны к подписи приложения и могут быть отозваны здесь.")
        }
        AlertDialog.Builder(this)
            .setTitle(
                if (inputAlreadyGranted) "Обновить разрешение EndXR?" else "Разрешить ввод и телеметрию EndXR?"
            )
            .setMessage(message)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Разрешить") { _, _ ->
                runCatching { manager.authorize(client.packageName) }
                    .onSuccess {
                        Toast.makeText(
                            this,
                            "Ввод и события жизненного цикла EndXR разрешены для " + client.label,
                            Toast.LENGTH_LONG
                        ).show()
                        window.decorView.post {
                            confirmGrantRuntimeTraceAccess(manager, client)
                        }
                    }
                    .onFailure { error ->
                        Toast.makeText(
                            this,
                            "Не удалось выдать доступ: " + (error.message ?: "ошибка Android"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
            }
            .show()
    }

    private fun confirmGrantRuntimeTraceAccess(
        manager: EndXrInputAccessManager,
        client: com.noyclic.questphonexr.runtime.EndXrInputClient
    ) {
        if (manager.isRuntimeTraceAuthorized(client)) return
        AlertDialog.Builder(this)
            .setTitle("Разрешить подробную трассировку EndXR?")
            .setMessage(
                "Отдельное необязательное разрешение для " + client.label + " (" + client.packageName + ").\n\n" +
                    "EndXR сможет сохранять последние 192 записи реальных OpenXR-вызовов: стадии Loader/Instance/Session/Swapchain/Frame, " +
                    "имена функций и расширений, XrResult и код ошибки, длительность, PID/thread ID, instance/session ID и ограниченные параметры EGL/GLES.\n\n" +
                    "Трассировка не читает экран, файлы, сохранения или содержимое игры. Она нужна для поиска причин чёрного экрана и ошибок запуска. " +
                    "Разрешение можно отозвать отдельно, не отключая ввод и lifecycle-телеметрию."
            )
            .setNegativeButton("Не сейчас", null)
            .setPositiveButton("Разрешить трассировку") { _, _ ->
                runCatching { manager.authorizeRuntimeTrace(client.packageName) }
                    .onSuccess {
                        Toast.makeText(
                            this,
                            "Подробная трассировка разрешена для " + client.label,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    .onFailure { error ->
                        Toast.makeText(
                            this,
                            "Не удалось разрешить трассировку: " + (error.message ?: "ошибка"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
            }
            .show()
    }

    private fun showRuntimeTraceOptions(
        manager: EndXrInputAccessManager,
        client: com.noyclic.questphonexr.runtime.EndXrInputClient
    ) {
        AlertDialog.Builder(this)
            .setTitle(client.label + " · Трассировка EndXR")
            .setItems(arrayOf("Диагностика чёрного экрана", "Отозвать доступ")) { _, index ->
                if (index == 1) {
                    confirmRevokeInputAccess(manager, client)
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Разрешить диагностику изображения?")
                        .setMessage(
                            "Дополнительное разрешение только для " + client.label + ". " +
                                "EndXR изредка проверит яркость нескольких точек в кадре игры до и после сборки стереоизображения. " +
                                "В журнал попадёт только признак «тёмно», «есть изображение» или «недоступно», " +
                                "без скриншотов, координат, цветов и видео. Отзывается вместе с подробной трассировкой."
                        )
                        .setNegativeButton("Не сейчас", null)
                        .setPositiveButton("Разрешить") { _, _ ->
                            runCatching { manager.authorizeRuntimeFrameSignal(client.packageName) }
                                .onSuccess {
                                    Toast.makeText(this, "Диагностика изображения разрешена", Toast.LENGTH_LONG).show()
                                }
                                .onFailure {
                                    Toast.makeText(this, "Не удалось разрешить диагностику: " +
                                        (it.message ?: "ошибка"), Toast.LENGTH_LONG).show()
                                }
                        }
                        .show()
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun confirmRevokeInputAccess(
        manager: EndXrInputAccessManager,
        client: com.noyclic.questphonexr.runtime.EndXrInputClient
    ) {
        AlertDialog.Builder(this)
            .setTitle("Отозвать доступ EndXR?")
            .setMessage(
                client.label + " (" + client.packageName + ") имеет read-only доступ к controller_state и write-only доступ к runtime_event. " +
                    "Можно отозвать только подробную трассировку, сохранив ввод и lifecycle-телеметрию, либо отозвать оба доступа."
            )
            .setNegativeButton("Оставить", null)
            .setNeutralButton("Отозвать только трассировку") { _, _ ->
                runCatching { manager.revokeRuntimeTrace(client.packageName) }
                    .onSuccess {
                        Toast.makeText(
                            this,
                            "Подробная трассировка отключена; ввод и lifecycle-телеметрия сохранены.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    .onFailure { error ->
                        Toast.makeText(
                            this,
                            "Не удалось отключить трассировку: " + (error.message ?: "ошибка"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
            }
            .setPositiveButton("Отозвать оба") { _, _ ->
                runCatching { manager.revoke(client.packageName) }
                    .onSuccess {
                        Toast.makeText(
                            this,
                            "Доступ EndXR отозван для " + client.label,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    .onFailure { error ->
                        Toast.makeText(
                            this,
                            "Не удалось отозвать доступ: " + (error.message ?: "ошибка Android"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
            }
            .show()
    }

    private fun openRuntimeBroker() {
        val brokerIntent = Intent().setClassName(
            AndroidRuntimeBrokerContract.INSTALLABLE_BROKER_PACKAGE,
            AndroidRuntimeBrokerContract.INSTALLABLE_BROKER_MAIN_ACTIVITY
        )
        runCatching {
            startActivity(brokerIntent)
        }.onFailure {
            val storeIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse(AndroidRuntimeBrokerContract.INSTALLABLE_BROKER_PLAY_STORE_URL)
            )
            runCatching { startActivity(storeIntent) }
                .onFailure { error ->
                    Toast.makeText(
                        this,
                        "Не удалось открыть OpenXR Runtime Broker: ${error.message ?: "приложение недоступно"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
        }
    }

    private fun showDeviceCompatibilityDetails(report: DeviceCompatibilityReport) {
        val progress = AlertDialog.Builder(this)
            .setTitle("Проверка GPU и графики")
            .setMessage("Проверяем временный GLES-контекст, Vulkan capabilities, APK и Android services…")
            .setCancelable(false)
            .create()
        progress.show()

        Thread({
            val nativeVulkan = runCatching { NativeVulkanProbe.inspect() }
            val gles = runCatching { OpenGlesEglProbe.inspect() }
            val details = buildString {
                append(report.deviceName)
                append(" · Android ").append(report.androidVersion)
                append(" (SDK ").append(report.sdkVersion).append(")\n")
                append("CPU: ").append(report.processorCount).append(" потоков · ")
                    .append(if (report.is64BitProcess) "64-bit" else "32-bit").append("\n")
                append("ABI: ").append(report.supportedAbis.joinToString().ifBlank { "неизвестно" }).append("\n")
                append("RAM: ").append(report.totalRamMb).append(" МБ всего, ")
                    .append(report.availableRamMb).append(" МБ свободно сейчас\n")
                append("OpenGL ES (Android): ").append(report.openGlEsVersion).append("\n")
                append("Vulkan (Android): ").append(report.vulkanApiVersion ?: "версия не сообщена")
                report.vulkanHardwareLevel?.let { append(" · hardware level ").append(it) }
                append("\n")
                report.rotationVectorSensorName?.let {
                    append("Датчик ориентации: ").append(it).append("\n")
                }

                append("\nАППАРАТНЫЕ ПРОВЕРКИ\n")
                report.checks.forEach { check ->
                    append("• ").append(check.title).append(" — ").append(check.status.label)
                        .append("\n").append(check.detail).append("\n\n")
                }

                append("NATIVE VULKAN PROBE\n")
                append(nativeVulkan.fold(
                    { it.toDisplayText() },
                    { error -> "Ошибка Vulkan probe: " + (error.message ?: error.javaClass.simpleName) }
                ))
                append("\n\nEGL / OPENGL ES PROBE\n")
                append(gles.fold(
                    { it.toDisplayText() },
                    { error -> "Ошибка EGL/GLES probe: " + (error.message ?: error.javaClass.simpleName) }
                ))
                append("\n\nИТОГ\n")
                append("Проверки Vulkan/GLES показывают доступность графических API, но сами по себе не подтверждают готовность EndXR Runtime.")
            }

            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    runCatching { progress.dismiss() }
                    val detailsDialog = AlertDialog.Builder(this)
                        .setTitle("Диагностика устройства / GPU")
                        .setMessage(details)
                        .setPositiveButton("Закрыть", null)
                        .setNeutralButton("Копировать отчёт", null)
                        .create()
                    detailsDialog.setOnShowListener {
                        detailsDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            clipboard.setPrimaryClip(
                                android.content.ClipData.newPlainText(
                                    "QuestPhoneXR compatibility report",
                                    details
                                )
                            )
                            Toast.makeText(this, "Отчёт скопирован. Теперь вставь его сюда одним сообщением.", Toast.LENGTH_LONG).show()
                        }
                    }
                    detailsDialog.show()
                } else {
                    runCatching { progress.dismiss() }
                }
            }
        }, "QuestPhoneXR-compatibility").start()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(12))
            setBackgroundResource(R.drawable.bg_nextvrera_atmosphere)
        }

        root.addView(button("← XR Shell").apply {
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(6) })

        root.addView(text(
            "NextVRera  /  БИБЛИОТЕКА",
            12f,
            0xFF9CA9BC.toInt(),
            Typeface.BOLD
        ))
        root.addView(text(
            "VR-игры",
            30f,
            Color.WHITE,
            Typeface.BOLD
        ).apply { setPadding(0, dp(3), 0, dp(4)) })
        root.addView(text(
            "Сборки, способы адаптации и реальные результаты тестов.",
            14f,
            0xFFD0D7E2.toInt()
        ))
        root.addView(text(
            "Устройство: " + currentDevice.displayName + " · Android " + currentDevice.androidVersion,
            13f,
            0xFF8FD3B5.toInt()
        ).apply { setPadding(0, dp(10), 0, dp(10)) })

        val disclaimer = text(
            "Важно: наличие Quest APK не означает совместимость с телефоном. " +
                "Статус «проверено» появляется только после сохранения реального теста.",
            12f,
            0xFFFFD28A.toInt()
        )
        disclaimer.background = rounded(0xFF29251D.toInt(), dp(12).toFloat())
        disclaimer.setPadding(dp(12), dp(10), dp(12), dp(10))
        root.addView(disclaimer)

        val runtimeReadinessPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(0xFF202630.toInt(), dp(12).toFloat())
        }
        runtimeReadinessPanel.addView(text(
            "ГОТОВНОСТЬ EndXR ДЛЯ СТОРОННИХ ИГР",
            12f,
            0xFF8FD3B5.toInt(),
            Typeface.BOLD
        ))
        runtimeReadinessPanel.addView(text(
            EndXrRuntimeReadiness.librarySummary,
            12f,
            0xFFD0D7E2.toInt()
        ).apply { setPadding(0, dp(5), 0, dp(7)) })
        runtimeReadinessPanel.addView(button("Показать возможности EndXR").apply {
            setOnClickListener { showRuntimeReadinessDialog() }
        })
        root.addView(runtimeReadinessPanel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val gameSessionPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(0xFF202630.toInt(), dp(12).toFloat())
        }
        gameSessionPanel.addView(text(
            "GAME HOST / ЖИВАЯ XR-СЕССИЯ",
            12f,
            0xFF8FD3B5.toInt(),
            Typeface.BOLD
        ))
        gameSessionStatusView = text(
            "Читаем последние события EndXR…",
            12f,
            0xFFD0D7E2.toInt()
        ).apply { setPadding(0, dp(7), 0, dp(8)) }
        gameSessionPanel.addView(gameSessionStatusView)
        gameSessionPanel.addView(button("Обновить состояние XR").apply {
            setOnClickListener { refreshGameSessionStatus() }
        })
        root.addView(gameSessionPanel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val compatibilityPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(0xFF202630.toInt(), dp(12).toFloat())
        }
        compatibilityPanel.addView(text(
            "ДИАГНОСТИКА УСТРОЙСТВА / GPU",
            12f,
            0xFF8FD3B5.toInt(),
            Typeface.BOLD
        ))
        deviceCompatibilityStatusView = text(
            "Проверяем датчики, память и графику…",
            12f,
            0xFFD0D7E2.toInt()
        ).apply { setPadding(0, dp(5), 0, dp(7)) }
        compatibilityPanel.addView(deviceCompatibilityStatusView)
        compatibilityPanel.addView(button("Проверить устройство и GPU").apply {
            setOnClickListener { refreshDeviceCompatibility(showDetails = true) }
        })
        root.addView(compatibilityPanel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val importApkButton = button("Quest APK · импорт и запуск через NextVRera").apply {
            contentDescription = "nextvrera:quest-apk-import"
            setOnClickListener {
                startActivity(Intent(this@GameLibraryActivity, ApkImportActivity::class.java))
            }
        }
        root.addView(importApkButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        root.addView(button("Сообщить об ошибке · Crash-лог").apply {
            setOnClickListener { showCrashReportDialog() }
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) })

        searchInput = EditText(this).apply {
            hint = "Поиск игры…"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF8A95A5.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(0xFF202630.toInt(), dp(10).toFloat())
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    renderGames()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        val searchParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12); bottomMargin = dp(10) }
        root.addView(searchInput, searchParams)

        cardsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(cardsContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })


        val openSaberMobileButton = button("Запустить Open Saber Mobile · Android/SBS").apply {
            setOnClickListener { launchOpenSaberMobile() }
        }
        root.addView(openSaberMobileButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        root.addView(text(
            "Запускается отдельная Android/SBS-сборка. Quest APK и EndXR runtime этим действием не эмулируются.",
            11f,
            0xFFB8C7DB.toInt()
        ).apply { setPadding(dp(4), dp(3), dp(4), dp(4)) })

        val vrPreviewButton = button("VR Shinecon · запустить стерео-тест")
        vrPreviewButton.setOnClickListener {
            startActivity(Intent(this, PhoneVrPreviewActivity::class.java))
        }
        val vrParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
        root.addView(vrPreviewButton, vrParams)

        val sandboxButton = button("Запустить VR-песочницу")
        sandboxButton.setOnClickListener {
            startActivity(Intent(this, SandboxActivity::class.java))
        }
        val sandboxParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }
        root.addView(sandboxButton, sandboxParams)

        val trackingButton = button("Открыть тест отслеживания рук")
        trackingButton.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java))
        }
        val trackingParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }
        root.addView(trackingButton, trackingParams)

        root.addView(text(
            "Ручные отчёты хранятся только на этом телефоне. Публикация и общая база появятся отдельно.",
            11f,
            0xFF8994A5.toInt()
        ).apply { setPadding(0, dp(8), 0, 0) })

        val pageScroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(root)
        }
        setContentView(pageScroll)
    }


    /**
     * Launches the separately published Android/SBS Open Saber port when installed.
     * This intentionally does not route the Quest-only APK through EndXR.
     */
    private fun launchOpenSaberMobile() {
        val candidates = OpenSaberMobileLauncher.findInstalledApps(packageManager)
        if (candidates.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("Open Saber Mobile не найден")
                .setMessage(
                    "Нужна отдельная Android/SBS-сборка Mobile Port, а не Quest APK. " +
                        "Установи её, затем вернись сюда и нажми эту кнопку снова."
                )
                .setPositiveButton("Открыть страницу Android-порта") { _, _ ->
                    openProject("https://sasukidasprime.itch.io/open-saber-port")
                }
                .setNegativeButton("Закрыть", null)
                .show()
            return
        }

        fun launch(packageName: String) {
            val intent = packageManager.getLaunchIntentForPackage(packageName)
            if (intent == null) {
                Toast.makeText(this, "У приложения не найден экран запуска.", Toast.LENGTH_LONG).show()
                return
            }
            runCatching {
                startActivity(intent)
            }.onFailure { error ->
                Toast.makeText(
                    this,
                    "Не удалось запустить Open Saber Mobile: ${error.message ?: "ошибка Android"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        if (candidates.size == 1) {
            launch(candidates.first().packageName)
        } else {
            AlertDialog.Builder(this)
                .setTitle("Выбери установленную сборку")
                .setItems(candidates.map { "${it.label} · ${it.packageName}" }.toTypedArray()) { _, index ->
                    launch(candidates[index].packageName)
                }
                .setNegativeButton("Отмена", null)
                .show()
        }
    }



    private fun showCrashReportDialog() {
        val store = CrashReportStore(this)
        val report = store.readPendingReport()
        val hasCrash = report != null
        val preview = TextView(this).apply {
            text = report ?: CrashReportFormatter.issueBody(null)
            textSize = 11f
            setTextColor(0xFFE1E7EF.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(10))
            typeface = Typeface.MONOSPACE
        }
        val scroll = ScrollView(this).apply {
            addView(preview)
            setBackgroundColor(0xFF111720.toInt())
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), 0, dp(18), 0)
            addView(text(
                if (hasCrash) {
                    "После сбоя QuestPhoneXR сохранил отчёт только на этом телефоне. Проверь его содержимое. Ничего не отправится без твоего нажатия."
                } else {
                    "Автоматического crash-лога пока нет. Можно открыть GitHub и описать проблему вручную."
                },
                13f,
                0xFF424A56.toInt()
            ))
            if (hasCrash) {
                addView(text(
                    "В отчёт входят версия приложения, модель устройства, версия Android, имя потока и stack trace. IMEI, Android ID и местоположение не собираются.",
                    12f,
                    0xFF596474.toInt()
                ).apply { setPadding(0, dp(7), 0, dp(7)) })
            }
            addView(scroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(260)
            ))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (hasCrash) "Отчёт о сбое" else "Сообщить об ошибке")
            .setView(content)
            .setPositiveButton("Открыть GitHub") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, store.githubIssueUri()))
                }.onFailure {
                    Toast.makeText(this, "Не удалось открыть GitHub.", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton(if (hasCrash) "Поделиться файлом" else "Копировать шаблон", null)
            .setNegativeButton(if (hasCrash) "Удалить отчёт" else "Закрыть", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (hasCrash) {
                    if (!store.sharePendingReport(this)) {
                        Toast.makeText(this, "Не удалось подготовить файл отчёта.", Toast.LENGTH_LONG).show()
                    }
                } else {
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                        "QuestPhoneXR issue template",
                        CrashReportFormatter.issueBody(null)
                    ))
                    Toast.makeText(this, "Шаблон скопирован.", Toast.LENGTH_SHORT).show()
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                if (hasCrash) {
                    store.deletePendingReport()
                    Toast.makeText(this, "Локальный crash-отчёт удалён.", Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun renderGames() {
        if (!::cardsContainer.isInitialized || !::searchInput.isInitialized) return
        cardsContainer.removeAllViews()
        val query = searchInput.text.toString().trim().lowercase(Locale.ROOT)
        val visibleGames = GameCatalog.entries.filter {
            it.title.lowercase(Locale.ROOT).contains(query) ||
                it.summary.lowercase(Locale.ROOT).contains(query) ||
                it.compatibilityNotes.lowercase(Locale.ROOT).contains(query)
        }

        if (visibleGames.isEmpty()) {
            cardsContainer.addView(text("Ничего не найдено.", 15f, 0xFFD0D7E2.toInt()))
            return
        }

        visibleGames.forEach { game ->
            cardsContainer.addView(createGameCard(game))
        }
    }

    private fun createGameCard(game: GameCatalogEntry): View {
        val reports = reportStore.getReports(game.id)
        val assessment = GameCompatibilityEvaluator.evaluate(currentDevice, reports)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(14), dp(15), dp(14))
            background = rounded(0xFF1B222D.toInt(), dp(14).toFloat())
        }

        card.addView(text(game.title, 19f, Color.WHITE, Typeface.BOLD))
        val stateColor = when (assessment.state) {
            CompatibilityState.NOT_TESTED -> 0xFFB8C2D0.toInt()
            CompatibilityState.LAUNCHES -> 0xFF8FE0B5.toInt()
            CompatibilityState.LIMITED -> 0xFFFFD28A.toInt()
            CompatibilityState.FAILED -> 0xFFFF9696.toInt()
        }
        val stateLabel = if (assessment.state == CompatibilityState.NOT_TESTED) {
            "НЕ ПРОВЕРЕНО НА ЭТОМ ТЕЛЕФОНЕ"
        } else {
            assessment.state.label.uppercase(Locale.ROOT)
        }
        val badge = text(stateLabel, 11f, stateColor, Typeface.BOLD)
        badge.setPadding(0, dp(5), 0, dp(7))
        card.addView(badge)

        card.addView(text(game.summary, 13f, 0xFFD0D7E2.toInt()))
        card.addView(text("Путь: " + game.portingPath.label, 12f, 0xFFB8C7DB.toInt())
            .apply { setPadding(0, dp(7), 0, dp(2)) })
        card.addView(text("Нагрузка: " + game.expectedLoad.label, 12f, 0xFFB8C7DB.toInt()))
        BuiltInGameInputProfiles.forGame(game.id)?.let { profile ->
            card.addView(text("Профиль управления для порта: " + profile.displayName, 12f, 0xFF9BC7F5.toInt())
                .apply { setPadding(0, dp(7), 0, dp(2)) })
            card.addView(text(profile.note, 11f, 0xFFAAB4C2.toInt()))
        }
        card.addView(text(game.compatibilityNotes, 12f, 0xFFAAB4C2.toInt())
            .apply { setPadding(0, dp(7), 0, dp(6)) })

        val latest = assessment.latestReport
        if (latest == null) {
            val reportText = if (reports.isEmpty()) {
                "Отчётов пока нет. Совместимость не подтверждена."
            } else {
                "Есть отчёты с других устройств: " + assessment.reportsForOtherDevices +
                    ". На этой модели теста пока нет."
            }
            card.addView(text(reportText, 12f, 0xFF9CA9BC.toInt()))
        } else {
            val date = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())
                .format(Date(latest.testedAtEpochMs))
            var reportLine = "Тест: " + currentDevice.displayName + " · Android " +
                latest.device.androidVersion + " · " + date
            if (assessment.androidVersionMatches == false) {
                reportLine += " (версия Android отличается)"
            }
            card.addView(text(reportLine, 12f, 0xFF8FD3B5.toInt()))
            val fpsLine = if (latest.averageFps == null) {
                "FPS: не измерялся"
            } else {
                "FPS: средний " + latest.averageFps +
                    (latest.minimumFps?.let { ", минимум " + it } ?: "")
            }
            card.addView(text(fpsLine, 12f, 0xFFD0D7E2.toInt()))
            if (latest.notes.isNotBlank()) {
                card.addView(text("Заметки: " + latest.notes, 12f, 0xFFAAB4C2.toInt())
                    .apply { setPadding(0, dp(4), 0, dp(4)) })
            }
            if (latest.isManualEntry) {
                card.addView(text("Локальный ручной отчёт — не опубликован", 11f, 0xFF8994A5.toInt()))
            }
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val testButton = button("Записать тест").apply {
            setOnClickListener { showAddReportDialog(game) }
        }
        actions.addView(testButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sourceButton = button("Проект").apply {
            setOnClickListener { openProject(game.projectUrl) }
        }
        val sourceParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginStart = dp(8) }
        actions.addView(sourceButton, sourceParams)
        card.addView(actions)

        if (game.secondaryUrl != null) {
            val secondary = button(game.secondaryUrlLabel ?: "Дополнительная страница").apply {
                setOnClickListener { openProject(game.secondaryUrl) }
            }
            card.addView(secondary)
        }

        val params = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
        card.layoutParams = params
        return card
    }

    private fun showAddReportDialog(game: GameCatalogEntry) {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
        }
        form.addView(text(
            "Записывай результат только после реального запуска игры. Отчёт будет сохранён локально.",
            13f,
            0xFF424A56.toInt()
        ))

        val outcomeSpinner = Spinner(this)
        val outcomes = TestOutcome.values().toList()
        outcomeSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            outcomes.map { it.label }
        )
        form.addView(outcomeSpinner)

        val averageFpsInput = numericInput("Средний FPS (необязательно)")
        val minimumFpsInput = numericInput("Минимальный FPS (необязательно)")
        val notesInput = EditText(this).apply {
            hint = "Версия игры, управление, вылеты, нагрев и другие заметки"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            setTextColor(Color.BLACK)
        }
        form.addView(averageFpsInput)
        form.addView(minimumFpsInput)
        form.addView(notesInput)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Тест: " + game.title)
            .setView(form)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val averageFps = parseFps(averageFpsInput.text.toString())
                val minimumFps = parseFps(minimumFpsInput.text.toString())
                if (averageFpsInput.text.isNotBlank() && averageFps == null) {
                    averageFpsInput.error = "Укажи число от 1 до 240"
                    return@setOnClickListener
                }
                if (minimumFpsInput.text.isNotBlank() && minimumFps == null) {
                    minimumFpsInput.error = "Укажи число от 1 до 240"
                    return@setOnClickListener
                }
                if (averageFps != null && minimumFps != null && minimumFps > averageFps) {
                    minimumFpsInput.error = "Минимальный FPS не может быть выше среднего"
                    return@setOnClickListener
                }

                val version = runCatching {
                    packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
                }.getOrDefault("unknown")
                reportStore.addReport(
                    game.id,
                    GameTestReport(
                        device = currentDevice,
                        outcome = outcomes[outcomeSpinner.selectedItemPosition],
                        testedAtEpochMs = System.currentTimeMillis(),
                        averageFps = averageFps,
                        minimumFps = minimumFps,
                        appVersion = version,
                        notes = notesInput.text.toString().trim()
                    )
                )
                dialog.dismiss()
                renderGames()
                Toast.makeText(this, "Локальный отчёт сохранён.", Toast.LENGTH_SHORT).show()
            }
        }
        dialog.show()
    }

    private fun numericInput(hintText: String): EditText = EditText(this).apply {
        hint = hintText
        inputType = InputType.TYPE_CLASS_NUMBER
        setTextColor(Color.BLACK)
    }

    private fun parseFps(value: String): Int? {
        if (value.isBlank()) return null
        return value.trim().toIntOrNull()?.takeIf { it in 1..240 }
    }

    private fun openProject(url: String?) {
        if (url.isNullOrBlank()) {
            Toast.makeText(this, "Ссылка пока не добавлена.", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, "Не удалось открыть страницу проекта.", Toast.LENGTH_SHORT).show()
        }
    }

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

    private fun rounded(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
