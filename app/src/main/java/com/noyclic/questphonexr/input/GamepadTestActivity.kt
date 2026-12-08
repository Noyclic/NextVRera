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
 * It intentionally does not claim access to controller-internal IMU data: Android's
 * SensorManager normally exposes phone sensors, not arbitrary HID controller sensors.
 */
class GamepadTestActivity : ComponentActivity(), InputManager.InputDeviceListener {
    private lateinit var reportView: TextView
    private lateinit var eventView: TextView
    private lateinit var inputManager: InputManager
    private val handler = Handler(Looper.getMainLooper())
    private val recentEvents = ArrayDeque<String>()
    private val latestAxes = linkedMapOf<Int, Map<Int, Float>>()
    private val pressedKeys = linkedMapOf<Int, MutableSet<Int>>()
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
            text = "ТЕСТ ДЖОЙСТИКА"
            textSize = 22f
            setTextColor(0xFF8FE0B5.toInt())
        })
        root.addView(TextView(this).apply {
            text = "Подключи оба VIDGES YZC-05. Нажимай кнопки и двигай стики по очереди. Экран должен оставаться открытым."
            textSize = 13f
            setTextColor(0xFFD0D7E2.toInt())
            setPadding(0, dp(6), 0, dp(10))
        })
        root.addView(Button(this).apply {
            text = "Скопировать диагностику"
            setOnClickListener {
                val text = buildReport()
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("NextVRera gamepad diagnostics", text))
                Toast.makeText(this@GamepadTestActivity, "Отчёт скопирован", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(Button(this).apply {
            text = "Очистить журнал"
            setOnClickListener {
                recentEvents.clear()
                pressedKeys.clear()
                latestAxes.clear()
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
            text = "ПОСЛЕДНИЕ СОБЫТИЯ"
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
        pressedKeys.remove(deviceId)
        record("DEVICE_REMOVED id=$deviceId")
    }
    override fun onInputDeviceChanged(deviceId: Int) = record("DEVICE_CHANGED id=$deviceId")

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val device = InputDevice.getDevice(event.deviceId)
        if (device != null && isController(device.sources)) {
            val keys = pressedKeys.getOrPut(device.id) { linkedSetOf() }
            if (event.action == KeyEvent.ACTION_DOWN) keys.add(event.keyCode)
            if (event.action == KeyEvent.ACTION_UP) keys.remove(event.keyCode)
            record("${device.name} key ${KeyEvent.keyCodeToString(event.keyCode)} ${if (event.action == KeyEvent.ACTION_DOWN) "DOWN" else "UP"}")
            renderReport()
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val device = InputDevice.getDevice(event.deviceId)
        if (device != null && (isController(event.source) || isController(device.sources))) {
            val axes = linkedMapOf<Int, Float>()
            device.motionRanges.forEach { range ->
                val value = event.getAxisValue(range.axis)
                axes[range.axis] = if (value.isFinite()) value else 0f
            }
            latestAxes[device.id] = axes
            val moving = axes.filterValues { abs(it) > 0.015f }
            if (moving.isNotEmpty()) {
                record("${device.name} axes " + moving.entries.joinToString { "${MotionEvent.axisToString(it.key)}=${"%.3f".format(Locale.US, it.value)}" })
            }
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
            appendLine("NextVRera — gamepad diagnostics")
            appendLine("Captured: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            appendLine("Android SDK: ${android.os.Build.VERSION.SDK_INT}")
            appendLine("Note: Android InputDevice reports standard HID keys/axes; this is not raw Bluetooth HCI capture.")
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
                appendLine("Six-axis IMU candidate axes (Android MotionEvent mapping; semantics must be verified):")
                val declaredAxes = device.motionRanges.map { it.axis }.toSet()
                val current = latestAxes[device.id].orEmpty()
                listOf(
                    MotionEvent.AXIS_X to "X",
                    MotionEvent.AXIS_Y to "Y",
                    MotionEvent.AXIS_Z to "Z",
                    MotionEvent.AXIS_RX to "RX",
                    MotionEvent.AXIS_RY to "RY",
                    MotionEvent.AXIS_RZ to "RZ"
                ).forEach { (axis, label) ->
                    val state = if (axis in declaredAxes) {
                        "%.4f".format(Locale.US, current[axis] ?: 0f)
                    } else {
                        "NOT_EXPOSED"
                    }
                    appendLine("  $label (${MotionEvent.axisToString(axis)}): $state")
                }
                device.motionRanges.forEach { range ->
                    appendLine("axis ${MotionEvent.axisToString(range.axis)} min=${range.min} max=${range.max} flat=${range.flat} fuzz=${range.fuzz} current=${latestAxes[device.id]?.get(range.axis) ?: 0f}")
                }
            }
            appendLine()
            appendLine("Recent events:")
            recentEvents.forEach(::appendLine)
            appendLine()
            appendLine("IMU: This report cannot prove controller gyro/accelerometer availability. SensorManager lists phone sensors, not necessarily sensors inside Bluetooth HID pads. A proprietary VIDGES protocol may need separate reverse engineering.")
        }
    }

    private fun renderReport() {
        if (!::reportView.isInitialized) return
        val now = SystemClock.uptimeMillis()
        if (now - lastRenderMs < 100L) return
        lastRenderMs = now
        reportView.text = buildReport()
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
