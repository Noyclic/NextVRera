package com.noyclic.questphonexr.sandbox

internal enum class SandboxInputSource(val label: String) {
    NONE("Нет ввода"),
    CAMERA_HANDS("Руки"),
    GAMEPAD("Геймпад"),
    CAMERA_HANDS_AND_GAMEPAD("Руки + геймпад")
}

internal enum class SandboxInputAction(val label: String) {
    NONE(""),
    REQUEST_PERMISSION("Разрешить камеру"),
    RETRY_LOCAL("Повторить камеру")
}

internal enum class SandboxInputStatus(val summary: String, val hint: String) {
    READY("", "Здесь показаны реальные источники ввода. Приложение не имитирует геймпад."),
    NO_CAMERA("Нет камеры", "Android не обнаружил камеру. Можно вернуться в настройки или подключить геймпад."),
    NO_PERMISSION("Нужен доступ к камере", "Разреши камеру, чтобы играть рукой без геймпада."),
    CAMERA_STARTING("Камера запускается", "Подожди первого кадра. Камеру не нужно перезапускать."),
    LOCAL_FAILURE("Ошибка камеры рук", "Повтори запуск камеры. Выбранный объектив останется прежним."),
    SHOW_HANDS("Покажи открытую ладонь", "В хорошо освещённом месте покажи целую ладонь выбранной камере. Если рука не появляется, повтори запуск камеры."),
    BACKGROUND_STARTING("Фоновая камера запускается", "Подожди первого кадра. Песочница не перезапускает фоновую камеру."),
    BACKGROUND_SHOW_HANDS("Фоновый трекер ждёт ладонь", "Покажи открытую ладонь выбранной камере. Фоновая камера останется включённой."),
    BACKGROUND_FAILURE("Фоновый трекер не готов", "Посмотри состояние фонового трекинга в настройках. Песочница не остановит службу."),
    ASSIGN_GAMEPAD("Геймпад не назначен", "Назначь подключённый геймпад руке в настройках «Контроллеры» или покажи ладонь камере.")
}

internal data class SandboxInputAvailability(
    val source: SandboxInputSource,
    val status: SandboxInputStatus,
    val action: SandboxInputAction = SandboxInputAction.NONE
)

internal data class SandboxInputFacts(
    val cameraHands: Boolean,
    val assignedGamepad: Boolean,
    val unassignedGamepad: Boolean,
    val cameraPermission: Boolean,
    val cameraPresent: Boolean,
    val localStarting: Boolean,
    val localFailure: Boolean,
    val backgroundOwnsCamera: Boolean,
    val backgroundStatus: String
) {
    fun resolve(): SandboxInputAvailability {
        val hands = cameraPermission && cameraHands
        val source = when {
            hands && assignedGamepad -> SandboxInputSource.CAMERA_HANDS_AND_GAMEPAD
            hands -> SandboxInputSource.CAMERA_HANDS
            assignedGamepad -> SandboxInputSource.GAMEPAD
            else -> SandboxInputSource.NONE
        }
        if (source != SandboxInputSource.NONE) return SandboxInputAvailability(source, SandboxInputStatus.READY)

        val status = when {
            !cameraPresent -> SandboxInputStatus.NO_CAMERA
            !cameraPermission -> SandboxInputStatus.NO_PERMISSION
            backgroundOwnsCamera -> when (backgroundStatus) {
                "running" -> SandboxInputStatus.BACKGROUND_SHOW_HANDS
                "starting", "recovering" -> SandboxInputStatus.BACKGROUND_STARTING
                else -> SandboxInputStatus.BACKGROUND_FAILURE
            }
            localStarting -> SandboxInputStatus.CAMERA_STARTING
            localFailure -> SandboxInputStatus.LOCAL_FAILURE
            unassignedGamepad -> SandboxInputStatus.ASSIGN_GAMEPAD
            else -> SandboxInputStatus.SHOW_HANDS
        }
        val action = when (status) {
            SandboxInputStatus.NO_PERMISSION -> SandboxInputAction.REQUEST_PERMISSION
            SandboxInputStatus.LOCAL_FAILURE, SandboxInputStatus.SHOW_HANDS -> SandboxInputAction.RETRY_LOCAL
            else -> SandboxInputAction.NONE
        }
        return SandboxInputAvailability(source, status, action)
    }
}
