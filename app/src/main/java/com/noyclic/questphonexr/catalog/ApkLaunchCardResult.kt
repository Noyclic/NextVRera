package com.noyclic.questphonexr.catalog

import com.noyclic.questphonexr.runtime.EndXrLaunchCapture

internal enum class ApkLaunchAvailability(val explanation: String, val disabledLabel: String = "") {
    NEEDS_INSTALL("APK импортирован, но не установлен. Нажми «Установить на Android».", "APK не установлен"),
    NEEDS_MATCHING_VERSION("Установлена другая версия. Установи импортированную сборку.", "Установлена другая версия"),
    NO_LAUNCHER("Android не нашёл экран запуска. Проверь, что установлен полный APK-набор со всеми split APK.", "Нет экрана запуска"),
    AUDIT_PENDING("Следующий шаг: дождись статического анализа APK.", "Анализ APK…"),
    IMPORT_AGAIN("Файл APK не найден. Импортируй его заново.", "Файл APK недоступен"),
    READY("Можно отправить запрос запуска. Совместимость с XR проверяется отдельно.");

    companion object {
        fun evaluate(
            installMatch: ImportedApkInstallMatch,
            launcherFound: Boolean,
            auditReady: Boolean,
            archiveAvailable: Boolean = true
        ): ApkLaunchAvailability = when {
            !archiveAvailable -> IMPORT_AGAIN
            installMatch == ImportedApkInstallMatch.NOT_INSTALLED -> NEEDS_INSTALL
            installMatch == ImportedApkInstallMatch.DIFFERENT_VERSION -> NEEDS_MATCHING_VERSION
            !launcherFound -> NO_LAUNCHER
            !auditReady -> AUDIT_PENDING
            else -> READY
        }
    }
}

/** Package-local summary: no trace, output samples, file paths, IDs or error strings. */
internal data class ApkLaunchCardResult(
    val managed: Boolean,
    val accepted: Boolean,
    val inputGranted: Boolean,
    val capture: EndXrLaunchCapture?
) {
    fun lines(): List<String> = buildList {
        add(if (managed) "Способ: через NextVRera + EndXR" else "Способ: обычный запуск Android")
        if (!accepted) {
            add("Запуск: Android отклонил запрос.")
            add("Дальше: проверь установленную версию и полный APK-набор.")
            return@buildList
        }
        add("Запуск: Android принял запрос.")
        val session = capture == EndXrLaunchCapture.SESSION_CREATED ||
            capture == EndXrLaunchCapture.SESSION_RUNNING ||
            capture == EndXrLaunchCapture.PROJECTION_COMPOSITED
        add(when {
            !managed -> "XR-сессия: не проверялась обычным запуском."
            session -> "XR-сессия: подтверждена EndXR."
            capture == EndXrLaunchCapture.INSTANCE_CREATED -> "XR-сессия: не подтверждена, EndXR видел только создание инстанса."
            else -> "XR-сессия: не подтверждена."
        })
        add(if (capture == EndXrLaunchCapture.PROJECTION_COMPOSITED) {
            "Кадры: EndXR скомпозировал изображение; видимое стерео не проверено."
        } else {
            "Кадры: композиция не подтверждена, видимое стерео не проверено."
        })
        add(if (inputGranted) {
            "Ввод: разрешён; использование игрой не подтверждено."
        } else {
            "Ввод: отдельное разрешение EndXR не выдавалось для этой попытки."
        })
        add(when {
            !managed -> "Дальше: для OpenXR-кандидата используй запуск через NextVRera + EndXR."
            capture == EndXrLaunchCapture.PROJECTION_COMPOSITED ->
                "Дальше: на телефоне отдельно проверь стерео, поворот головы и каждую руку."
            session -> "Дальше: проверь, появился ли кадр в игре, и сохрани новый отчёт."
            else -> "Дальше: проверь активный RuntimeBroker в подготовке EndXR и сохрани отчёт возврата."
        })
    }

    fun encode(): String = "$managed|$accepted|$inputGranted|${capture?.name.orEmpty()}"

    companion object {
        fun decode(raw: String?): ApkLaunchCardResult? {
            val parts = raw?.split('|', limit = 5) ?: return null
            if (parts.size != 4) return null
            val managed = parts[0].toBooleanStrictOrNull() ?: return null
            val accepted = parts[1].toBooleanStrictOrNull() ?: return null
            val input = parts[2].toBooleanStrictOrNull() ?: return null
            val capture = parts[3].takeIf(String::isNotEmpty)?.let { stage ->
                EndXrLaunchCapture.entries.firstOrNull { it.name == stage } ?: return null
            }
            if ((!managed && (input || capture != null)) || (!accepted && capture != null)) return null
            return ApkLaunchCardResult(managed, accepted, input, capture)
        }
    }
}
