package com.noyclic.questphonexr.input

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import kotlin.math.abs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Read-only diagnostic for Android's public input event surface.
 *
 * This records Android KeyEvent/MotionEvent metadata. It is not a Bluetooth HCI
 * sniffer and cannot see HID reports that Android's input stack does not expose.
 */
class GamepadTestActivity : ComponentActivity(), InputManager.InputDeviceListener {
    private lateinit var reportView: TextView
    private lateinit var eventView: TextView
    private lateinit var orientationPreview: ControllerOrientationPreview
    private lateinit var inputManager: InputManager
    private val handler = Handler(Looper.getMainLooper())
    private val recentEvents = ArrayDeque<String>()
    private val latestAxes = linkedMapOf<Int, Map<Int, Float>>()
    private val axisEventAtMs = linkedMapOf<Int, Long>()
    private val pressedKeys = linkedMapOf<Int, MutableSet<Int>>()
    private val lastKeyDetails = linkedMapOf<Int, String>()
    private var lastRenderMs = 0L

    private val refreshTask = object : Runnable {
        override fun run() {
            renderReport()
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        inputManager = getSystemService(Context.INPUT_SERVICE) as InputManager
        inputManager.registerInputDeviceListener(this, handler)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            setBackgroundColor(0xFF101722.toInt())
        }
        root.addView(TextView(this).apply {
            text = "ТЕСТ ДЖОЙСТИКА / IMU"
            textSize = 22f
            setTextColor(0xFF8FE0B5.toInt())
        })
        root.addView(TextView(this).apply {
            text = "Подключи оба VIDGES YZC-05. Проверяй по одному: кнопки, стики, затем наклоны и вращения. Экран оставь открытым."
            textSize = 13f
            setTextColor(0xFFD0D7E2.toInt())
            setPadding(0, dp(6), 0, dp(10))
        })
        root.addView(TextView(this).apply {
            text = "3D-НАПРАВЛЕНИЕ КОНТРОЛЛЕРОВ"
            textSize = 14f
            setTextColor(0xFF8FE0B5.toInt())
            setPadding(0, dp(8), 0, dp(4))
        })
        root.addView(TextView(this).apply {
            text = "Прямоугольники показывают предварительный поворот по RX/RY/RZ. Это пока не откалиброванная IMU-ориентация."
            textSize = 11f
            setTextColor(0xFFFFD18A.toInt())
        })
        orientationPreview = ControllerOrientationPreview(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(220)
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(orientationPreview)
        root.addView(Button(this).apply {
            text = "Скопировать диагностику"
            setOnClickListener {
                val report = buildReport()
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("NextVRera gamepad diagnostics", report))
                Toast.makeText(this@GamepadTestActivity, "Отчёт скопирован", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(Button(this).apply {
            text = "Очистить журнал и измерения"
            setOnClickListener {
                recentEvents.clear()
                pressedKeys.clear()
                latestAxes.clear()
                axisEventAtMs.clear()
                lastKeyDetails.clear()
                renderReport()
            }
        })
        reportView = TextView(this).apply {
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(0xFFE4EAF2.toInt())
            setPadding(0, dp(10), 0, dp(10))
        }
        eventView = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(0xFF9BC7F5.toInt())
        }
        root.addView(reportView)
        root.addView(TextView(this).apply {
            text = "ПОСЛЕДНИЕ ANDROID INPUT EVENTS"
            textSize = 14f
            setTextColor(0xFF8FE0B5.toInt())
            setPadding(0, dp(10), 0, dp(4))
        })
        root.addView(eventView)
        setContentView(ScrollView(this).apply { addView(root) })
        renderReport()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshTask)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshTask)
        super.onPause()
    }

    override fun onDestroy() {
        inputManager.unregisterInputDeviceListener(this)
        super.onDestroy()
    }

    override fun onInputDeviceAdded(deviceId: Int) = record("DEVICE_ADDED id=$deviceId")

    override fun onInputDeviceRemoved(deviceId: Int) {
        latestAxes.remove(deviceId)
        axisEventAtMs.remove(deviceId)
        pressedKeys.remove(deviceId)
        lastKeyDetails.remove(deviceId)
        record("DEVICE_REMOVED id=$deviceId")
    }

    override fun onInputDeviceChanged(deviceId: Int) = record("DEVICE_CHANGED id=$deviceId")

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val device = InputDevice.getDevice(event.deviceId)
        if (device != null && isController(device.sources)) {
            val keys = pressedKeys.getOrPut(device.id) { linkedSetOf() }
            if (event.action == KeyEvent.ACTION_DOWN) keys.add(event.keyCode)
            if (event.action == KeyEvent.ACTION_UP) keys.remove(event.keyCode)
            val action = when (event.action) {
                KeyEvent.ACTION_DOWN -> "DOWN"
                KeyEvent.ACTION_UP -> "UP"
                else -> "ACTION_${event.action}"
            }
            val details = "keyCode=${event.keyCode}(${KeyEvent.keyCodeToString(event.keyCode)}) " +
                "scanCode=${event.scanCode} action=$action repeat=${event.repeatCount} " +
                "meta=0x${event.metaState.toString(16)} flags=0x${event.flags.toString(16)} " +
                "source=0x${event.source.toString(16)} deviceId=${event.deviceId}"
            lastKeyDetails[device.id] = details
            record("${device.name} $details")
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val device = InputDevice.getDevice(event.deviceId)
        if (device != null && (isController(event.source) || isController(device.sources))) {
            val axes = linkedMapOf<Int, Float>()
            device.motionRanges.forEach { range ->
                val value = event.getAxisValue(range.axis)
                if (value.isFinite()) axes[range.axis] = value
            }
            latestAxes[device.id] = axes
            axisEventAtMs[device.id] = SystemClock.uptimeMillis()
            val moving = axes.filterValues { abs(it) > 0.015f }
            val changedText = moving.entries.joinToString { "${MotionEvent.axisToString(it.key)}=${"%.3f".format(Locale.US, it.value)}" }
            record("${device.name} MOTION action=${event.action} source=0x${event.source.toString(16)} " +
                "deviceId=${event.deviceId} history=${event.historySize} axes={$changedText}")
            renderReport()
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    private fun buildReport(): String {
        val devices = InputDevice.getDeviceIds().toList()
            .mapNotNull { deviceId -> InputDevice.getDevice(deviceId) }
            .filter { device -> isController(device.sources) }
        return buildString {
            appendLine("NextVRera — gamepad / IMU diagnostics")
            appendLine("Captured: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            appendLine("Android SDK: ${android.os.Build.VERSION.SDK_INT}")
            appendLine("API scope: Android KeyEvent + MotionEvent only; no raw Bluetooth/HCI capture.")
            appendLine("Controller devices: ${devices.size}")
            devices.forEach { device ->
                appendLine()
                appendLine("DEVICE id=${device.id}")
                appendLine("name=${device.name}")
                appendLine("descriptor=${device.descriptor}")
                appendLine("vendorId=${device.vendorId} productId=${device.productId}")
                appendLine("sources=0x${device.sources.toString(16)} virtual=${device.isVirtual}")
                appendLine("keyboardType=${device.keyboardType}")
                appendLine("keysDown=${pressedKeys[device.id].orEmpty().joinToString { KeyEvent.keyCodeToString(it) }}")
                appendLine("lastKeyEvent=${lastKeyDetails[device.id] ?: "NO_KEY_EVENT_YET"}")
                appendLine("Six candidate axes (not proof of physical IMU semantics):")
                val declaredAxes = device.motionRanges.map { it.axis }.toSet()
                val current = latestAxes[device.id]
                listOf(
                    MotionEvent.AXIS_X to "X",
                    MotionEvent.AXIS_Y to "Y",
                    MotionEvent.AXIS_Z to "Z",
                    MotionEvent.AXIS_RX to "RX",
                    MotionEvent.AXIS_RY to "RY",
                    MotionEvent.AXIS_RZ to "RZ"
                ).forEach { (axis, label) ->
                    val state = when {
                        axis !in declaredAxes -> "NOT_DECLARED_BY_ANDROID"
                        current == null || axis !in current -> "DECLARED_NO_EVENT_YET"
                        else -> "%.4f".format(Locale.US, current[axis])
                    }
                    appendLine("  $label (${MotionEvent.axisToString(axis)}): $state")
                }
                appendLine("lastMotionEventAgeMs=" + (axisEventAtMs[device.id]?.let { SystemClock.uptimeMillis() - it } ?: "NO_MOTION_EVENT_YET"))
                device.motionRanges.forEach { range ->
                    val value = current?.get(range.axis)
                    val valueText = value?.let { "%.4f".format(Locale.US, it) } ?: "NO_EVENT_YET"
                    appendLine("axis ${MotionEvent.axisToString(range.axis)} min=${range.min} max=${range.max} flat=${range.flat} fuzz=${range.fuzz} current=$valueText")
                }
            }
            appendLine()
            appendLine("Recent Android input events:")
            recentEvents.forEach(::appendLine)
            appendLine()
            appendLine("Interpretation: NOT_DECLARED_BY_ANDROID means the public InputDevice descriptor does not list that axis. It does not prove the physical controller has no IMU.")
            appendLine("If the controller sends motion in vendor-specific HID reports that Android does not map to KeyEvent/MotionEvent, this screen cannot observe those packets. Next step then requires a separately authorized Bluetooth/HID capture or descriptor/protocol analysis.")
            appendLine("Axis X/Y/Z and RX/RY/RZ are candidates only. Their physical meaning must be established by controlled movement; some axes can be used by sticks/triggers.")
        }
    }

    private fun renderReport() {
        if (!::reportView.isInitialized) return
        val now = SystemClock.uptimeMillis()
        if (now - lastRenderMs < 100L) return
        lastRenderMs = now
        reportView.text = buildReport()
        val connectedControllers = InputDevice.getDeviceIds().toList()
            .mapNotNull { deviceId -> InputDevice.getDevice(deviceId) }
            .filter { device -> isController(device.sources) }
            .take(2)
        orientationPreview.setControllerAxes(
            connectedControllers.map { device ->
                device.name to (latestAxes[device.id] ?: emptyMap())
            }
        )
        eventView.text = recentEvents.toList().asReversed().take(35).joinToString("\n")
    }

    private fun record(message: String) {
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        recentEvents.addLast("$stamp $message")
        while (recentEvents.size > 120) recentEvents.removeFirst()
        renderReport()
    }

    private fun isController(sources: Int): Boolean =
        (sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
