package com.noyclic.questphonexr

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.noyclic.questphonexr.catalog.ApkImportActivity
import com.noyclic.questphonexr.catalog.GameLibraryActivity
import com.noyclic.questphonexr.diagnostics.CrashReportStore
import com.noyclic.questphonexr.runtime.EndXrGameSessionMonitor
import com.noyclic.questphonexr.runtime.EndXrGameSessionReadResult
import com.noyclic.questphonexr.sandbox.SandboxActivity
import com.noyclic.questphonexr.ui.applyNextVreraStyle
import com.noyclic.questphonexr.ui.nextVreraToneFor
import com.noyclic.questphonexr.vr.PhoneVrPreviewActivity

/**
 * App-owned home surface for NextVRera.
 *
 * Third-party games remain separate Android tasks/processes. This Activity owns
 * launch/navigation and live EndXR session visibility; it does not embed or
 * capture a foreign app window.
 */
class XrShellActivity : ComponentActivity() {

    private lateinit var sessionTitle: TextView
    private lateinit var sessionDetails: TextView
    private lateinit var resumeLastGameButton: Button
    private lateinit var shellScrollView: ScrollView

    private val shellPreferences by lazy {
        getSharedPreferences("nextvrera_xr_shell", MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildShell()
        refreshSessionStatus()
        showPendingCrashReportIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        refreshSessionStatus()
        if (::shellScrollView.isInitialized) {
            // Always reveal the Shell home when returning from another app-owned
            // screen or from a third-party game task.
            shellScrollView.post { shellScrollView.scrollTo(0, 0) }
        }
    }


    private fun showPendingCrashReportIfNeeded() {
        val store = CrashReportStore(this)
        if (!store.shouldPromptForPendingReport()) return

        val report = store.readPendingReport().orEmpty()
        store.markPrompted()
        AlertDialog.Builder(this)
            .setTitle("Предыдущий запуск завершился с ошибкой")
            .setMessage(report.ifBlank { "Android сохранил сведения о предыдущем завершении приложения." })
            .setPositiveButton("Открыть GitHub") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, store.githubIssueUri()))
                }.onFailure {
                    Toast.makeText(this, "Не удалось открыть GitHub.", Toast.LENGTH_LONG).show()
                }
            }
            .setNeutralButton("Поделиться отчётом") { _, _ ->
                if (!store.sharePendingReport(this)) {
                    Toast.makeText(this, "Не удалось подготовить файл отчёта.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun buildShell() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundResource(R.drawable.bg_nextvrera_atmosphere)
        }

        content.addView(text(
            "NEXTVRERA  ·  GVXRS",
            11f,
            0xFF8FD3B5.toInt(),
            Typeface.BOLD
        ))
        content.addView(text(
            "XR SHELL",
            30f,
            Color.WHITE,
            Typeface.BOLD
        ).apply { setPadding(0, dp(2), 0, dp(2)) })
        content.addView(text(
            "Домашняя оболочка, запуск игр и состояние EndXR в одном месте.",
            13f,
            0xFFD0D7E2.toInt()
        ).apply { setPadding(0, 0, 0, dp(10)) })

        val sessionPanel = panel()
        sessionPanel.addView(text(
            "GAME HOST  /  ТЕКУЩАЯ XR-СЕССИЯ",
            12f,
            0xFF8FD3B5.toInt(),
            Typeface.BOLD
        ))
        sessionTitle = text(
            "Проверяем состояние EndXR…",
            17f,
            0xFFF2F7FF.toInt(),
            Typeface.BOLD
        ).apply { setPadding(0, dp(7), 0, dp(3)) }
        sessionDetails = text(
            "Читаем последние события runtime.",
            12f,
            0xFFD0D7E2.toInt()
        )
        sessionPanel.addView(sessionTitle)
        sessionPanel.addView(sessionDetails.apply { setPadding(0, 0, 0, dp(8)) })

        resumeLastGameButton = actionButton("Вернуться к последней игре") {
            resumeLastGame()
        }.apply {
            isEnabled = false
            contentDescription = "nextvrera:shell-resume-last-game"
        }
        sessionPanel.addView(resumeLastGameButton, matchWidth())
        sessionPanel.addView(actionButton("Обновить состояние XR") {
            refreshSessionStatus()
        }, matchWidth().apply { topMargin = dp(5) })
        content.addView(sessionPanel, matchWidth().apply { bottomMargin = dp(10) })

        val launchPanel = panel()
        launchPanel.addView(text(
            "ЗАПУСК И ИНСТРУМЕНТЫ",
            12f,
            0xFF8FD3B5.toInt(),
            Typeface.BOLD
        ).apply { setPadding(0, 0, 0, dp(5)) })
        launchPanel.addView(actionButton("Открыть библиотеку") {
            startActivity(Intent(this, GameLibraryActivity::class.java))
        }, matchWidth())
        launchPanel.addView(actionButton("Импорт / управление APK") {
            startActivity(
                Intent(this, ApkImportActivity::class.java)
                    .putExtra(ApkImportActivity.EXTRA_RETURN_TO_SHELL, true)
            )
        }, matchWidth().apply { topMargin = dp(5) })
        launchPanel.addView(actionButton("Открыть VR-песочницу") {
            startActivity(Intent(this, SandboxActivity::class.java))
        }, matchWidth().apply { topMargin = dp(5) })
        launchPanel.addView(actionButton("Руки и контроллеры · диагностика") {
            startActivity(Intent(this, MainActivity::class.java))
        }, matchWidth().apply { topMargin = dp(5) })
        launchPanel.addView(actionButton("VR Shinecon · стерео-тест") {
            startActivity(Intent(this, PhoneVrPreviewActivity::class.java))
        }, matchWidth().apply { topMargin = dp(5) })
        content.addView(launchPanel, matchWidth().apply { bottomMargin = dp(10) })

        content.addView(actionButton("Выбор режима") {
            startActivity(Intent(this, ModeSelectionActivity::class.java))
        }, matchWidth())

        content.addView(text(
            "Quest APK запускается отдельным Android-приложением. NextVRera управляет запуском и показывает телеметрию EndXR; интерфейс поверх чужой игры пока не встраивается. Вернуться в оболочку можно после возврата Android к задаче NextVRera.",
            11f,
            0xFF9CA9BC.toInt()
        ).apply { setPadding(0, dp(10), 0, 0) })

        shellScrollView = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            isVerticalScrollBarEnabled = true
            addView(content)
        }
        setContentView(shellScrollView)
    }

    private fun refreshSessionStatus() {
        val result = runCatching { EndXrGameSessionMonitor.read(this) }.getOrNull()
        if (result == null) {
            sessionTitle.text = "Состояние EndXR недоступно"
            sessionTitle.setTextColor(0xFFFF9696.toInt())
            sessionDetails.text = "Не удалось прочитать события runtime. Игровой запуск не блокируется."
            updateResumeGameButton(shellPreferences.getString(KEY_LAST_GAME_PACKAGE, null))
            return
        }

        when (result) {
            EndXrGameSessionReadResult.NoEvents -> {
                sessionTitle.text = "Ожидаем первую XR-сессию"
                sessionTitle.setTextColor(0xFFD0D7E2.toInt())
                sessionDetails.text =
                    "Пока нет событий от Quest APK. Импортируй игру и запускай её через менеджер APK; разрешения EndXR запрашиваются отдельно."
                updateResumeGameButton(shellPreferences.getString(KEY_LAST_GAME_PACKAGE, null))
            }
            is EndXrGameSessionReadResult.Unavailable -> {
                sessionTitle.text = "Не удалось прочитать EndXR"
                sessionTitle.setTextColor(0xFFFFD28A.toInt())
                sessionDetails.text = result.reason
                updateResumeGameButton(shellPreferences.getString(KEY_LAST_GAME_PACKAGE, null))
            }
            is EndXrGameSessionReadResult.Available -> {
                val snapshot = result.snapshot
                val observedPackage = snapshot.callerPackage
                    ?.takeIf { it.isNotBlank() && it != packageName }
                if (observedPackage != null) {
                    shellPreferences.edit().putString(KEY_LAST_GAME_PACKAGE, observedPackage).apply()
                }

                val age = if (snapshot.eventAgeMillis < 1_000L) {
                    "только что"
                } else {
                    (snapshot.eventAgeMillis / 1_000L)
                        .let { "$it сек. назад" }
                }
                sessionTitle.text = snapshot.phase.label
                sessionTitle.setTextColor(when {
                    snapshot.phase.name.contains("STALE") -> 0xFFFF9696.toInt()
                    snapshot.compositedFrameCount > 0L -> 0xFF8FE0B5.toInt()
                    else -> 0xFFFFD28A.toInt()
                })
                sessionDetails.text = buildString {
                    append("Игра: ").append(observedPackage ?: snapshot.callerPackage ?: "не определена")
                    append("\nXR session: ").append(if (snapshot.sessionRunning) "running" else "not running")
                    append("\nКомпозиции projection-кадров: ").append(snapshot.compositedFrameCount)
                    append("\nПоследнее событие: ").append(age)
                    append("\nRuntime PID: ").append(snapshot.runtimePid)
                    snapshot.firstFailureStage?.let { append("\nПервая ошибка: ").append(it) }
                    snapshot.lastSuccessfulStage?.let { append("\nПоследняя успешная стадия: ").append(it) }
                    append("\nСчётчик подтверждает EndXR-композицию в EGL-поверхность игры, а не физический scan-out дисплея.")
                }
                updateResumeGameButton(
                    observedPackage ?: shellPreferences.getString(KEY_LAST_GAME_PACKAGE, null)
                )
            }
        }
    }

    private fun updateResumeGameButton(packageName: String?) {
        val launchIntent = packageName
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { packageManager.getLaunchIntentForPackage(it) }.getOrNull() }
        resumeLastGameButton.isEnabled = launchIntent != null
        resumeLastGameButton.text = if (launchIntent == null) {
            "Последняя игра пока недоступна"
        } else {
            "Вернуться к игре · " + applicationLabel(packageName!!)
        }
    }

    private fun resumeLastGame() {
        val packageName = shellPreferences.getString(KEY_LAST_GAME_PACKAGE, null)
        if (packageName.isNullOrBlank()) {
            Toast.makeText(this, "Ещё нет подтверждённого пакета игры.", Toast.LENGTH_SHORT).show()
            return
        }
        val launchIntent = runCatching {
            packageManager.getLaunchIntentForPackage(packageName)
        }.getOrNull()
        if (launchIntent == null) {
            Toast.makeText(this, "У последней игры больше нет доступного экрана запуска.", Toast.LENGTH_LONG).show()
            return
        }
        runCatching { startActivity(launchIntent) }.onFailure { error ->
            Toast.makeText(
                this,
                "Android не смог открыть игру: ${error.message ?: "ошибка запуска"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun applicationLabel(packageName: String): String = runCatching {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(packageName)

    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = rounded(0xFF202630.toInt(), dp(13).toFloat())
    }

    private fun actionButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            applyNextVreraStyle(nextVreraToneFor(label))
            setOnClickListener { onClick() }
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

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val KEY_LAST_GAME_PACKAGE = "last_game_package"
    }
}
