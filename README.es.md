# NextVRera

[English](README.md) · [Русский](README.ru.md) · **Español**

<p align="center">
  <img src="docs/assets/nextvrera-hero.svg" alt="NextVRera y GVXRS: un visor 3D y un teléfono con una vista estereoscópica" width="100%" />
</p>

<p align="center"><strong>Realidad virtual con un teléfono Android.</strong><br>
Un entorno de pruebas estereoscópico, seguimiento de manos con la cámara y un runtime experimental de OpenXR.</p>

<p align="center">
  <a href="#inicio-rápido"><strong>Probar NextVRera</strong></a> ·
  <a href="#qué-funciona"><strong>Qué funciona</strong></a> ·
  <a href="#galería-de-conceptos"><strong>Galería</strong></a> ·
  <a href="#compilar-desde-el-código-fuente"><strong>Compilar</strong></a> ·
  <a href="#documentación"><strong>Documentación</strong></a> ·
  <a href="CHANGELOG.md"><strong>Historial de cambios</strong></a>
</p>

> **Primer hito con un juego · 12 de diciembre de 2026:** BoredSaber llegó al menú estereoscópico en un Redmi Note 13 4G y la vista respondió al giro de la cabeza. En una prueba posterior también se pudieron mover los sables con las manos, pero con retrasos y saltos. El resultado corresponde a una configuración concreta: no confirma que se pueda jugar con fluidez ni la compatibilidad con otras aplicaciones de Quest.

## Inicio rápido

1. **Descarga el APK de prueba.** Abre [Android CI](https://github.com/Noyclic/NextVRera/actions/workflows/android.yml), elige una ejecución reciente que haya pasado y ofrezca el artefacto verificado **`NextVRera-signed-test-apk`**, y extrae el APK del ZIP.
2. **Empieza por el Sandbox.** En XR Shell, abre **VR Sandbox** para probar el renderizado estereoscópico y el control con las manos mediante la cámara. No necesitas un visor para el teléfono. Si el ID de la aplicación y el certificado de firma coinciden, puedes actualizar sin desinstalar la versión de prueba. No mezcles las compilaciones de prueba firmadas con APK de depuración normales. Exporta los datos que quieras conservar antes de desinstalar.
3. **Prueba OpenXR externo por separado.** Sigue la [guía del cliente de prueba](docs/OPENXR_LOADER_VALIDATION.md) para comprobar la detección del runtime y la creación de una sesión antes de intentar abrir un juego. La biblioteca de APK analiza el paquete y sugiere cómo iniciarlo, pero importar un APK no demuestra que sea compatible.

## Qué funciona

| Componente | Estado |
| --- | --- |
| **Sandbox** | Escena estereoscópica dentro de la aplicación, interacción mediante el gesto de pinza y **Orbits**, un minijuego en el que llevas esferas luminosas hasta un aro. |
| **Seguimiento de manos** | MediaPipe sigue hasta dos manos. La posición de las palmas y los dedos se estima a partir de la cámara; no equivale a mandos 6DoF calibrados. |
| **GVXRS Mobile / EndXR** | Runtime nativo de OpenXR para Android, con estereoscopía GLES, un cliente externo para probar el cargador, compatibilidad parcial con Actions y permisos de entrada limitados a cada paquete. La compatibilidad se prueba aplicación por aplicación. |
| **LiteRT / QNN DSP** | Banco de pruebas experimental e independiente. Permite comparar CPU y DSP con un modelo importado compatible. Todavía no sustituye al seguimiento de manos en tiempo real. |
| **GVXRS Link** | Un host para PC y un cliente independiente para Android muestran un patrón estereoscópico de prueba. La captura de juegos reales y el PCVR inalámbrico aún no están implementados. |
| **GVXRS Legacy** | Investigación de Gear VR. El núcleo del ciclo de vida se ha probado en un host, pero aún no hay una capa de compatibilidad para VrApi ni un compositor para juegos. |

## Galería de conceptos

| **01 / Sandbox estereoscópico** | **02 / Seguimiento de manos** |
| --- | --- |
| [![Una esfera luminosa de Orbits en el Sandbox estereoscópico](docs/assets/gallery/blender/sandbox-orbits.webp)](docs/assets/gallery/blender/sandbox-orbits.webp) | [![Una mano 3D violeta con puntos de seguimiento](docs/assets/gallery/blender/hand-landmarks.webp)](docs/assets/gallery/blender/hand-landmarks.webp) |
| **03 / Mandos** | **04 / Runtime de OpenXR** |
| [![Dos mandos con palancas y botones](docs/assets/gallery/blender/controller-input.webp)](docs/assets/gallery/blender/controller-input.webp) | [![Aplicación XR, cargador y runtime EndXR](docs/assets/gallery/blender/openxr-flow.webp)](docs/assets/gallery/blender/openxr-flow.webp) |

Imágenes renderizadas en Blender a partir de cuatro escenas 3D editables. Son ilustraciones conceptuales, no capturas de la aplicación Android.

[**Descargar el proyecto de Blender**](docs/assets/gallery/blender/NextVRera-XR-Lab.blend?raw=true) · Incluye cámaras, luces y modelos. Selecciona una imagen para verla a tamaño completo.

<details>
<summary>Ilustraciones anteriores y diagramas técnicos</summary>

[Sandbox estereoscópico](docs/assets/gallery/sandbox-orbits.svg) · [Puntos de la mano](docs/assets/gallery/hand-landmarks.svg) · [Mandos](docs/assets/gallery/controller-input.svg) · [Flujo de OpenXR](docs/assets/gallery/openxr-flow.svg)

[Orbits](docs/assets/gallery/sandbox-orbits.webp) · [Seguimiento de manos](docs/assets/gallery/hand-landmarks.webp) · [Mandos](docs/assets/gallery/controller-input.webp) · [Runtime](docs/assets/gallery/openxr-flow.webp)

</details>

## Compilar desde el código fuente

**Herramientas:** JDK 17 · Gradle 8.13 · Android SDK 36 · NDK 27.2.12479018 · CMake 3.22.1. La aplicación principal necesita **Android 10 / API 29 o posterior**. Usa un teléfono físico para probar la cámara, los sensores, el rendimiento sostenido y los juegos reales.

Abre el repositorio en Android Studio y sincroniza Gradle, o ejecuta este comando si ya tienes Gradle instalado. El repositorio no incluye el JAR de Gradle Wrapper.

```bash
gradle --no-daemon :app:assembleDebug :runtime-client-probe:assembleDebug
```

Los APK de depuración quedan en `build/outputs/apk/debug/` dentro de cada módulo. **Android CI** ejecuta pruebas nativas, pruebas JVM y comprobaciones básicas en un emulador de Android 15. Un resultado correcto en el emulador no demuestra la calidad del seguimiento, la tasa de fotogramas ni la compatibilidad con juegos en un teléfono. Los artefactos firmados se verifican por separado de los APK de depuración usados en el emulador.

## Documentación

| Si quieres… | Consulta |
| --- | --- |
| Entender los componentes | [Arquitectura](docs/ARCHITECTURE.md) |
| Seguir el progreso del runtime o diagnosticar una sesión XR | [Implementación y límites de GVXRS Mobile](docs/ENDXR_RUNTIME.md) · [Validación del cargador](docs/OPENXR_LOADER_VALIDATION.md) |
| Analizar un APK o revisar permisos de entrada | [Compatibilidad de dispositivos](docs/DEVICE_COMPATIBILITY.md) · [Seguridad de la entrada entre procesos](docs/IPC_SECURITY.md) |
| Probar la vista previa del PC al teléfono | [Configurar el cliente Android](endvr-client/README.md) · [Diseño de GVXRS Link](docs/ENDVR_STREAMING_DESIGN.md) |
| Explorar el trabajo con Gear VR | [Diseño de GVXRS Legacy](docs/ENDGVR_LEGACY_DESIGN.md) |

<details>
<summary>Nombres del proyecto y licencias</summary>

**NextVRera** es la aplicación para Android. **GVXRS Core** es la capa compartida para los formatos de datos de seguimiento y el diagnóstico. El ID de la aplicación, `com.noyclic.questphonexr`, y el nombre de la biblioteca, `libendxr_openxr.so`, se mantienen por compatibilidad.

El código fuente de NextVRera se distribuye bajo la licencia MIT salvo que un archivo o una dependencia indique lo contrario. Las bibliotecas, los SDK, el código de juegos, los recursos y los modelos de terceros conservan sus propias licencias.

</details>
