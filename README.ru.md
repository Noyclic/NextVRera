# NextVRera

[English](README.md) · **Русский** · [Español](README.es.md)

<p align="center">
  <img src="docs/assets/nextvrera-hero.svg" alt="NextVRera и GVXRS: 3D-модель VR-очков и телефона со стереоизображением" width="100%" />
</p>

<p align="center"><strong>VR на Android-смартфоне.</strong><br>
Стереоскопическая песочница, трекинг рук через камеру и экспериментальный рантайм OpenXR.</p>

<p align="center">
  <a href="#быстрый-старт"><strong>Попробовать</strong></a> ·
  <a href="#что-работает"><strong>Что работает</strong></a> ·
  <a href="#галерея-концептов"><strong>Галерея</strong></a> ·
  <a href="#сборка-из-исходников"><strong>Сборка</strong></a> ·
  <a href="#документация"><strong>Документация</strong></a> ·
  <a href="CHANGELOG.md"><strong>Список изменений</strong></a>
</p>

> **Первая игра · 12 декабря 2026 года:** на Redmi Note 13 4G открылось стереоменю BoredSaber, а изображение реагировало на поворот головы. В следующем тесте камера позволила двигать мечами руками, но движения запаздывали и дёргались. Это результат на одном устройстве, а не подтверждение полноценной игры или совместимости с другими Quest-приложениями.

## Быстрый старт

1. **Скачай тестовый APK.** В [Android CI](https://github.com/Noyclic/NextVRera/actions/workflows/android.yml) выбери недавний успешный запуск с проверенным артефактом **`NextVRera-signed-test-apk`** и распакуй APK из ZIP.
2. **Начни с песочницы.** В XR Shell открой **VR Sandbox**, чтобы проверить стерео и управление руками через камеру. VR-очки для телефона необязательны. Если идентификатор приложения и сертификат подписи совпадают, не удаляй установленную тестовую версию перед обновлением. Не смешивай подписанные тестовые сборки с обычными debug APK. Перед удалением приложения сохрани нужные данные.
3. **Проверь внешний OpenXR отдельно.** По [руководству к пробнику](docs/OPENXR_LOADER_VALIDATION.md) проверь обнаружение рантайма и создание сессии, прежде чем запускать игру. Библиотека APK анализирует пакет и подсказывает способ запуска, но импорт не подтверждает совместимость.

## Что работает

| Компонент | Состояние |
| --- | --- |
| **Песочница** | Стереосцена внутри приложения, управление щипком и мини-игра **«Орбиты»**, где нужно переносить светящиеся сферы в кольцо. |
| **Трекинг рук** | MediaPipe отслеживает до двух рук. Положение ладоней и пальцев вычисляется по изображению камеры; это не калиброванные контроллеры с 6DoF. |
| **GVXRS Mobile / EndXR** | Нативный рантайм OpenXR для Android: стерео через GLES, отдельный пробник загрузчика, частичная поддержка Actions и разрешение ввода для конкретного пакета. Совместимость проверяется для каждого приложения отдельно. |
| **LiteRT / QNN DSP** | Отдельный экспериментальный пробник модели. Для совместимой импортированной модели можно сравнить CPU и DSP. Он пока не заменяет трекинг рук в реальном времени. |
| **GVXRS Link** | Хост на ПК и отдельный клиент для Android показывают сгенерированный стереотест. Захват реальной игры и беспроводной PCVR пока не реализованы. |
| **GVXRS Legacy** | Исследование Gear VR. Ядро жизненного цикла прошло тесты на компьютере, но прослойки VrApi и игрового композитора пока нет. |

## Галерея концептов

| **01 / Стереопесочница** | **02 / Трекинг рук через камеру** |
| --- | --- |
| [![Светящаяся сфера «Орбит» в стереопесочнице](docs/assets/gallery/blender/sandbox-orbits.webp)](docs/assets/gallery/blender/sandbox-orbits.webp) | [![Фиолетовая 3D-модель руки с точками трекинга](docs/assets/gallery/blender/hand-landmarks.webp)](docs/assets/gallery/blender/hand-landmarks.webp) |
| **03 / Контроллеры** | **04 / Рантайм OpenXR** |
| [![Два контроллера со стиками и кнопками](docs/assets/gallery/blender/controller-input.webp)](docs/assets/gallery/blender/controller-input.webp) | [![Приложение XR, загрузчик и рантайм EndXR](docs/assets/gallery/blender/openxr-flow.webp)](docs/assets/gallery/blender/openxr-flow.webp) |

Рендеры сделаны в Blender из четырёх редактируемых 3D-сцен. Это концепты, а не скриншоты приложения.

[**Скачать проект Blender**](docs/assets/gallery/blender/NextVRera-XR-Lab.blend?raw=true) · Камеры, освещение и модели внутри. Нажми на любой рендер, чтобы открыть его крупнее.

<details>
<summary>Предыдущие иллюстрации и технические схемы</summary>

[Стереопесочница](docs/assets/gallery/sandbox-orbits.svg) · [Точки трекинга руки](docs/assets/gallery/hand-landmarks.svg) · [Контроллеры](docs/assets/gallery/controller-input.svg) · [Схема OpenXR](docs/assets/gallery/openxr-flow.svg)

[«Орбиты»](docs/assets/gallery/sandbox-orbits.webp) · [Трекинг рук](docs/assets/gallery/hand-landmarks.webp) · [Контроллеры](docs/assets/gallery/controller-input.webp) · [Рантайм](docs/assets/gallery/openxr-flow.webp)

</details>

## Сборка из исходников

**Инструменты:** JDK 17 · Gradle 8.13 · Android SDK 36 · NDK 27.2.12479018 · CMake 3.22.1. Основное приложение требует **Android 10 / API 29 или новее**. Камеру, датчики, производительность под длительной нагрузкой и реальные игры проверяй на физическом телефоне.

Открой репозиторий в Android Studio и синхронизируй Gradle или выполни команду ниже с установленным Gradle. Файла Gradle Wrapper JAR в репозитории нет.

```bash
gradle --no-daemon :app:assembleDebug :runtime-client-probe:assembleDebug
```

Debug APK появятся в `build/outputs/apk/debug/` каждого модуля. **Android CI** запускает нативные и JVM-тесты и базовые проверки в эмуляторе Android 15. Эмулятор не подтверждает качество трекинга, частоту кадров и совместимость игр на телефоне. Подписанные артефакты проверяются отдельно от debug APK эмулятора.

## Документация

| Задача | Что читать |
| --- | --- |
| Разобраться в компонентах | [Архитектура](docs/ARCHITECTURE.md) |
| Следить за прогрессом рантайма или проверить XR-сессию | [Реализация и ограничения GVXRS Mobile](docs/ENDXR_RUNTIME.md) · [Проверка загрузчика](docs/OPENXR_LOADER_VALIDATION.md) |
| Проанализировать APK или проверить разрешения ввода | [Совместимость устройств](docs/DEVICE_COMPATIBILITY.md) · [Защита межпроцессного ввода](docs/IPC_SECURITY.md) |
| Попробовать передачу тестового изображения с ПК | [Настройка Android-клиента](endvr-client/README.md) · [Проектирование GVXRS Link](docs/ENDVR_STREAMING_DESIGN.md) |
| Узнать о работе с Gear VR | [Проектирование GVXRS Legacy](docs/ENDGVR_LEGACY_DESIGN.md) |

<details>
<summary>Имена компонентов и лицензирование</summary>

**NextVRera** — приложение для Android. **GVXRS Core** — общий слой для передачи данных трекинга и диагностики. Идентификатор приложения `com.noyclic.questphonexr` и имя библиотеки `libendxr_openxr.so` сохранены ради совместимости.

Исходный код NextVRera распространяется по лицензии MIT, если для конкретного файла или сторонней зависимости не указано иное. Сторонние библиотеки, SDK, игровой код, ресурсы и модели сохраняют свои лицензии.

</details>
