package com.noyclic.questphonexr.runtime

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import com.noyclic.questphonexr.vr.PhoneVrMath
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.noyclic.questphonexr.tracking.HandLandmarkerController
import com.noyclic.questphonexr.tracking.HandCameraPreference
import com.noyclic.questphonexr.tracking.HandTrackingFrame
import com.noyclic.questphonexr.tracking.HandTrackingMetricsSnapshot
import com.noyclic.questphonexr.tracking.TrackingProviderId
import com.noyclic.questphonexr.tracking.TrackingProviderAvailability
import com.noyclic.questphonexr.tracking.RtmposeLiteRtRunner
import com.noyclic.questphonexr.tracking.RtmposeModelStore
import com.noyclic.questphonexr.tracking.RtmposeHandRefinementCoordinator
import com.noyclic.questphonexr.tracking.RtmposeRefinementOutcome
import com.noyclic.questphonexr.tracking.NaturalGestureResult
import com.google.mediapipe.tasks.core.Delegate
import java.util.concurrent.Executors


/**
 * Process-local diagnostics for the persistent camera pipeline.
 * The Sandbox Activity can read this while the foreground service owns CameraX.
 */
internal object EndXrHandTrackingDiagnostics {
    @Volatile private var cameraState = "stopped"
    @Volatile private var cameraLens = "unknown"
    @Volatile private var cameraWidthPx = 0
    @Volatile private var cameraHeightPx = 0
    @Volatile private var configuredMaxHands = 2
    @Volatile private var configuredInferenceIntervalMs = 100L
    @Volatile private var configuredPreferGpuDelegate = true
    @Volatile private var metrics = HandTrackingMetricsSnapshot(
        receivedFrames = 0L,
        submittedFrames = 0L,
        completedFrames = 0L,
        droppedBusyFrames = 0L,
        droppedIntervalFrames = 0L,
        lastPreprocessingMs = 0L,
        averagePreprocessingMs = 0f
    )
    @Volatile private var resultCount = 0L
    @Volatile private var lastResultTimestampMs = 0L
    @Volatile private var lastResultHands = -1
    @Volatile private var resultFps = 0f
    @Volatile private var lastError = ""
    @Volatile private var latestFrame = HandTrackingFrame(0L, emptyList())
    @Volatile private var latestFrameReceivedAtMs = 0L
    @Volatile private var latestProviderId = "none"
    @Volatile private var recoveryAttempt = 0
    @Volatile private var recoveryLimit = 3
    @Volatile private var lastRecoveryReason = ""
    @Volatile private var lastRecoveryAtMs = 0L
    @Volatile private var lastLeftNaturalGesture = NaturalGestureResult.EMPTY
    @Volatile private var lastRightNaturalGesture = NaturalGestureResult.EMPTY

    fun begin(
        widthPx: Int,
        heightPx: Int,
        maxHands: Int,
        inferenceIntervalMs: Long,
        preferGpuDelegate: Boolean = true
    ) {
        cameraState = "starting"
        cameraLens = "unknown"
        cameraWidthPx = widthPx
        cameraHeightPx = heightPx
        configuredMaxHands = maxHands
        configuredInferenceIntervalMs = inferenceIntervalMs
        configuredPreferGpuDelegate = preferGpuDelegate
        metrics = metrics.copy(
            receivedFrames = 0L,
            submittedFrames = 0L,
            completedFrames = 0L,
            droppedBusyFrames = 0L,
            droppedIntervalFrames = 0L,
            lastPreprocessingMs = 0L,
            averagePreprocessingMs = 0f,
            lastInferenceMs = 0L,
            averageInferenceMs = 0f,
            lastResultProcessingMs = 0L,
            averageResultProcessingMs = 0f,
            delegateName = "CPU",
            delegateInitThreadId = 0L,
            lastAnalyzeThreadId = 0L,
            delegateThreadMatchesAnalyzer = false,
            lastFrameWidthPx = 0,
            lastFrameHeightPx = 0,
            lastFrameFormat = 0,
            lastFrameRotationDegrees = 0,
            lastFrameRowStride = 0,
            lastFramePixelStride = 0,
            lastFrameLumaMean = 0f,
            lastFrameLumaStdDev = 0f
        )
        resultCount = 0L
        lastResultTimestampMs = 0L
        lastResultHands = -1
        resultFps = 0f
        lastError = ""
        latestFrame = HandTrackingFrame(0L, emptyList())
        latestFrameReceivedAtMs = 0L
        latestProviderId = "none"
        EndXrTrackingInputBridge.clearFrames()
        recoveryAttempt = 0
        recoveryLimit = 3
        lastRecoveryReason = ""
        lastRecoveryAtMs = 0L
        lastLeftNaturalGesture = NaturalGestureResult.EMPTY
        lastRightNaturalGesture = NaturalGestureResult.EMPTY
    }

    fun updateInferenceInterval(intervalMs: Long) {
        configuredInferenceIntervalMs = intervalMs
    }

    fun cameraSelected(frontCamera: Boolean) {
        cameraLens = if (frontCamera) "front" else "back"
        cameraState = "binding"
    }

    fun markStarting() {
        cameraState = "starting"
    }

    fun markRecovering(
        reason: String,
        attempt: Int,
        maxAttempts: Int,
        atUptimeMs: Long = android.os.SystemClock.uptimeMillis()
    ) {
        cameraState = "recovering"
        recoveryAttempt = attempt
        recoveryLimit = maxAttempts
        lastRecoveryReason = reason.replace('\n', ' ').replace('\r', ' ')
        lastRecoveryAtMs = atUptimeMs.coerceAtLeast(0L)
    }

    fun markRunning() {
        cameraState = "running"
    }

    fun markError(message: String) {
        cameraState = "error"
        lastError = message.replace('\n', ' ').replace('\r', ' ')
    }

    fun markStopped() {
        EndXrTrackingInputBridge.clearFrames()
        // Keep the failure reason visible after stopSelf() triggers onDestroy().
        // A new start calls begin(), which resets the previous error.
        if (cameraState != "error") cameraState = "stopped"
    }

    fun currentState(): String = cameraState

    fun updateMetrics(snapshot: HandTrackingMetricsSnapshot) {
        metrics = snapshot
    }

    fun updateNaturalGestures(left: NaturalGestureResult, right: NaturalGestureResult) {
        lastLeftNaturalGesture = left
        lastRightNaturalGesture = right
    }

    fun onFrame(frame: HandTrackingFrame, providerId: String) {
        val previous = lastResultTimestampMs
        if (previous > 0L && frame.timestampMs > previous) {
            resultFps = (1000f / (frame.timestampMs - previous)).coerceAtMost(240f)
        }
        lastResultTimestampMs = frame.timestampMs
        lastResultHands = frame.handCount
        resultCount += 1L
        latestFrame = frame
        latestFrameReceivedAtMs = android.os.SystemClock.uptimeMillis()
        latestProviderId = providerId
    }

    fun latestHandFrame(): HandTrackingFrame = latestFrame

    fun latestHandFrameReceivedAtMs(): Long = latestFrameReceivedAtMs

    fun currentMetrics(): HandTrackingMetricsSnapshot = metrics

    fun currentError(): String = lastError

    fun latestFps(): Float = resultFps

    fun latestHands(): Int = lastResultHands.coerceAtLeast(0)

    private fun diagnosticUptimeMillis(): Long =
        runCatching { android.os.SystemClock.uptimeMillis() }.getOrDefault(0L)

    fun report(): String {
        val snapshot = metrics
        val providerSnapshot = EndXrTrackingInputBridge.diagnosticSnapshot()
        val trackingHealth = EndXrTrackingInputBridge.healthSnapshot()
        val timestamp = lastResultTimestampMs
        val nowUptimeMs = diagnosticUptimeMillis()
        val resultAgeMs = if (timestamp > 0L && nowUptimeMs >= timestamp) {
            nowUptimeMs - timestamp
        } else {
            -1L
        }
        return buildString {
            append("service_hand_tracking_state=").append(cameraState).append('\n')
            append("service_recovery_attempt=").append(recoveryAttempt).append('\n')
            append("service_recovery_limit=").append(recoveryLimit).append('\n')
            append("service_last_recovery_reason=").append(lastRecoveryReason).append('\n')
            append("service_last_recovery_at_ms=").append(lastRecoveryAtMs).append('\n')
            append("service_camera_lens=").append(cameraLens).append('\n')
            append("service_camera_width_px=").append(cameraWidthPx).append('\n')
            append("service_camera_height_px=").append(cameraHeightPx).append('\n')
            appendLine("service_configured_max_hands=${configuredMaxHands}")
            appendLine("service_minimum_inference_interval_ms=${configuredInferenceIntervalMs}")
            appendLine("service_preferred_delegate=${if (configuredPreferGpuDelegate) "GPU" else "CPU"}")
            appendLine("service_actual_delegate=${snapshot.delegateName}")
            append("service_model_input_width_px=").append(latestFrame.inputWidthPx).append('\n')
            append("service_model_input_height_px=").append(latestFrame.inputHeightPx).append('\n')
            append("service_camera_frames_received=").append(snapshot.receivedFrames).append('\n')
            append("service_mediapipe_frames_submitted=").append(snapshot.submittedFrames).append('\n')
            append("service_mediapipe_results_completed=").append(snapshot.completedFrames).append('\n')
            append("service_mediapipe_callbacks_received=").append(snapshot.callbackCount).append('\n')
            append("service_mediapipe_callbacks_matched=").append(snapshot.matchedCallbackCount).append('\n')
            append("service_mediapipe_callbacks_unmatched=").append(snapshot.unmatchedCallbackCount).append('\n')
            append("service_last_submitted_timestamp_ms=").append(snapshot.lastSubmittedTimestampMs).append('\n')
            append("service_last_callback_timestamp_ms=").append(snapshot.lastCallbackTimestampMs).append('\n')
            append("service_callback_image_is_separate_wrapper=").append(snapshot.lastCallbackImageWasSeparateWrapper).append('\n')
            append("service_mediapipe_frames_dropped_busy=").append(snapshot.droppedBusyFrames).append('\n')
            append("service_mediapipe_frames_dropped_interval=").append(snapshot.droppedIntervalFrames).append('\n')
            append("service_hand_result_count=").append(resultCount).append('\n')
            append("service_hand_result_fps=").append(resultFps).append('\n')
            append("service_last_result_hands=").append(lastResultHands).append('\n')
            append("service_last_result_age_ms=").append(resultAgeMs).append('\n')
            append("service_tracking_active_provider=").append(latestProviderId).append('\n')
            append(com.noyclic.questphonexr.tracking.TrackingHealthDiagnostics.format(trackingHealth))
            append("service_tracking_selection_mode=").append(providerSnapshot.mode.name).append('\n')
            append("service_tracking_requested_provider=").append(providerSnapshot.requestedProvider.wireId).append('\n')
            append("service_tracking_provider_reason=").append(providerSnapshot.reason).append('\n')
            append("service_tracking_provider_catalog=").append(
                providerSnapshot.statusByProvider.entries.joinToString(",") { entry ->
                    entry.key.wireId + ":" + entry.value.name.lowercase()
                }
            ).append('\n')
            append("service_tracking_provider_health=").append(
                providerSnapshot.healthByProvider.entries.joinToString("|") { entry ->
                    val health = entry.value
                    entry.key.wireId +
                        ":accepted=" + health.acceptedFrames +
                        ":rejected=" + health.rejectedFrames +
                        ":age_ms=" + (health.latestFrameAgeMs ?: -1L) +
                        ":latency_ms=" + (health.latestPipelineLatencyMs ?: -1L) +
                        ":avg_latency_ms=" + health.averagePipelineLatencyMs +
                        ":quality=" + (health.latestQualityScore ?: -1f) +
                        ":last_rejection=" + (health.lastRejection?.name ?: "none")
                }
            ).append('\n')
            append("service_left_natural_gesture=").append(lastLeftNaturalGesture.gesture.name).append('\n')
            append("service_left_natural_gesture_confidence=").append(lastLeftNaturalGesture.confidence).append('\n')
            append("service_left_natural_gesture_source=").append(if (lastLeftNaturalGesture.usedWorldLandmarks) "world" else "image_or_none").append('\n')
            append("service_right_natural_gesture=").append(lastRightNaturalGesture.gesture.name).append('\n')
            append("service_right_natural_gesture_confidence=").append(lastRightNaturalGesture.confidence).append('\n')
            append("service_right_natural_gesture_source=").append(if (lastRightNaturalGesture.usedWorldLandmarks) "world" else "image_or_none").append('\n')
            appendLine("service_mediapipe_delegate=${snapshot.delegateName}")
            appendLine("service_mediapipe_delegate_init_thread_id=${snapshot.delegateInitThreadId}")
            appendLine("service_mediapipe_analyzer_thread_id=${snapshot.lastAnalyzeThreadId}")
            appendLine("service_mediapipe_delegate_thread_matches_analyzer=${snapshot.delegateThreadMatchesAnalyzer}")
            append("service_last_preprocessing_ms=").append(snapshot.lastPreprocessingMs).append('\n')
            appendLine("service_last_inference_ms=${snapshot.lastInferenceMs}")
            appendLine("service_average_inference_ms=${snapshot.averageInferenceMs}")
            appendLine("service_last_result_processing_ms=${snapshot.lastResultProcessingMs}")
            appendLine("service_average_result_processing_ms=${snapshot.averageResultProcessingMs}")
            append("service_last_frame_width_px=").append(snapshot.lastFrameWidthPx).append('\n')
            append("service_last_frame_height_px=").append(snapshot.lastFrameHeightPx).append('\n')
            append("service_last_frame_format=").append(snapshot.lastFrameFormat).append('\n')
            append("service_last_frame_rotation_degrees=").append(snapshot.lastFrameRotationDegrees).append('\n')
            append("service_last_frame_row_stride=").append(snapshot.lastFrameRowStride).append('\n')
            append("service_last_frame_pixel_stride=").append(snapshot.lastFramePixelStride).append('\n')
            append("service_last_frame_luma_mean=").append(snapshot.lastFrameLumaMean).append('\n')
            append("service_last_frame_luma_stddev=").append(snapshot.lastFrameLumaStdDev).append('\n')
            append("service_last_error=").append(lastError).append('\n')
        }
    }
}

/**
 * User-started CameraX foreground service. It keeps MediaPipe pinch/grip
 * publishing after Sandbox has paused and an external OpenXR app is foreground.
 *
 * This service does not intercept Android input events from other applications.
 */
class EndXrHandTrackingService : Service(), LifecycleOwner, SensorEventListener {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recoveryPolicy = TrackingRecoveryPolicy()
    private var cameraStartAttemptAtMs = 0L
    private var recoveryInProgress = false
    private var managedGameToken: String? = null
    private var pendingRecoveryRunnable: Runnable? = null
    private val trackingWatchdog = object : Runnable {
        override fun run() {
            if (!activeOrPending) return
            if (EndXrCameraCommandPolicy.shouldStopForRevocation(activeOrPending, cameraPermissionGranted())) {
                stopAfterPermissionLoss()
                return
            }
            EndXrTrackingInputBridge.tick()
            checkTrackingHealth()
            mainHandler.postDelayed(this, WATCHDOG_POLL_INTERVAL_MS)
        }
    }
    private val servicePreferences by lazy {
        getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }
    private val sensorManager by lazy { getSystemService(SENSOR_SERVICE) as SensorManager }
    private val displayManager by lazy { getSystemService(DISPLAY_SERVICE) as DisplayManager }
    private val rotationSensor by lazy {
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    }
    private val deviceRotationScratch = FloatArray(9)
    private val displayRotationScratch = FloatArray(9)
    private val quaternionScratch = FloatArray(4)

    @Volatile private var handTracker: HandLandmarkerController? = null
    @Volatile private var rtmposeLiteRtRunner: RtmposeLiteRtRunner? = null
    @Volatile private var rtmposeRefinementCoordinator: RtmposeHandRefinementCoordinator? = null
    @Volatile private var rtmposeRefinementEnabled = false
    private var cameraProvider: ProcessCameraProvider? = null
    private var analysisUseCase: ImageAnalysis? = null
    @Volatile private var cameraGeneration = 0L
    private var cameraWidthPx = DEFAULT_WIDTH_PX
    private var cameraHeightPx = DEFAULT_HEIGHT_PX
    private var maxHands = DEFAULT_MAX_HANDS
    private var minimumInferenceIntervalMs = DEFAULT_INFERENCE_INTERVAL_MS
    private var preferGpuDelegate = true
    private var modelInputWidthPx = minOf(DEFAULT_WIDTH_PX, MAX_MODEL_INPUT_WIDTH_PX)
    private var modelInputHeightPx = minOf(DEFAULT_HEIGHT_PX, MAX_MODEL_INPUT_HEIGHT_PX)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            activeOrPending = false
            cancelPendingRecovery()
            mainHandler.removeCallbacks(trackingWatchdog)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val isLiveUpdate = intent?.action == ACTION_UPDATE_INTERVAL ||
            intent?.action == ACTION_UPDATE_RTMPOSE_REFINEMENT
        val permissionGranted = cameraPermissionGranted()
        if (!permissionGranted) {
            stopAfterPermissionLoss()
            return START_NOT_STICKY
        }
        if (isLiveUpdate && !EndXrCameraCommandPolicy.acceptLiveUpdate(
                activeOrPending, lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED),
                permissionGranted
            )
        ) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_UPDATE_INTERVAL) {
            val updatedInterval = intent.getLongExtra(EXTRA_INTERVAL_MS, minimumInferenceIntervalMs)
                .coerceIn(0L, 1_000L)
            minimumInferenceIntervalMs = updatedInterval
            servicePreferences.edit().putLong(EXTRA_INTERVAL_MS, updatedInterval).apply()
            handTracker?.updateMinimumInferenceIntervalMs(updatedInterval)
            EndXrHandTrackingDiagnostics.updateInferenceInterval(updatedInterval)
            Log.i(TAG, "Updated live inference interval to ${updatedInterval}ms")
            return activeRestartMode()
        }
        if (intent?.action == ACTION_UPDATE_RTMPOSE_REFINEMENT) {
            rtmposeRefinementEnabled = intent.getBooleanExtra(
                EXTRA_RTMPOSE_REFINEMENT_ENABLED,
                servicePreferences.getBoolean(KEY_RTMPOSE_REFINEMENT_ENABLED, false)
            )
            servicePreferences.edit()
                .putBoolean(KEY_RTMPOSE_REFINEMENT_ENABLED, rtmposeRefinementEnabled)
                .apply()
            if (rtmposeRefinementEnabled) startRtmposeRefinement()
            else stopRtmposeRefinement()
            return activeRestartMode()
        }

        val requestedGameToken = intent?.getStringExtra(EXTRA_GAME_CAMERA_TOKEN)
        if (requestedGameToken != null && requestedGameToken != gameCameraOwner) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        managedGameToken = requestedGameToken
        cancelPendingRecovery()
        recoveryPolicy.reset()
        readConfiguration(intent)
        gameProfileActive = intent?.action == ACTION_GAME_TRACKING
        EndXrHandTrackingDiagnostics.begin(
            cameraWidthPx,
            cameraHeightPx,
            maxHands,
            minimumInferenceIntervalMs,
            preferGpuDelegate
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification("Камера рук готовится для EndXR"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                )
            } else {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification("Камера рук готовится для EndXR")
                )
            }
            activeOrPending = true
            if (rtmposeRefinementEnabled) startRtmposeRefinement()
        } catch (error: Exception) {
            activeOrPending = false
            EndXrHandTrackingDiagnostics.markError(error.message ?: "Could not enter foreground service state.")
            Log.e(TAG, "Could not enter camera foreground-service state", error)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (lifecycleRegistry.currentState == Lifecycle.State.CREATED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        }
        startHeadOrientationTracking()
        startCamera()
        mainHandler.removeCallbacks(trackingWatchdog)
        mainHandler.postDelayed(trackingWatchdog, WATCHDOG_POLL_INTERVAL_MS)
        return activeRestartMode()
    }

    private fun activeRestartMode(): Int = when {
        managedGameToken != null -> START_NOT_STICKY
        gameProfileActive -> START_REDELIVER_INTENT
        else -> START_STICKY
    }

    private fun cameraPermissionGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun stopAfterPermissionLoss() {
        activeOrPending = false
        cameraGeneration++
        mainHandler.removeCallbacks(trackingWatchdog)
        cancelPendingRecovery()
        EndXrHandTrackingDiagnostics.markError("Camera permission is not granted")
        EndXrTrackingInputBridge.clearFrames()
        stopSelf()
    }

    private fun readConfiguration(intent: Intent?) {
        // START_STICKY restarts are delivered with a null Intent. Retain the latest
        // user-selected settings so recovery does not silently fall back to 320x240.
        val savedWidth = servicePreferences.getInt(EXTRA_WIDTH, DEFAULT_WIDTH_PX)
        val savedHeight = servicePreferences.getInt(EXTRA_HEIGHT, DEFAULT_HEIGHT_PX)
        val savedMaxHands = servicePreferences.getInt(EXTRA_MAX_HANDS, DEFAULT_MAX_HANDS)
        val savedInterval = servicePreferences.getLong(
            EXTRA_INTERVAL_MS,
            DEFAULT_INFERENCE_INTERVAL_MS
        )
        val savedPreferGpuDelegate = servicePreferences.getBoolean(EXTRA_PREFER_GPU, true)
        rtmposeRefinementEnabled = servicePreferences.getBoolean(KEY_RTMPOSE_REFINEMENT_ENABLED, false)
        val savedModelInputWidth = servicePreferences.getInt(
            EXTRA_MODEL_INPUT_WIDTH,
            minOf(savedWidth, MAX_MODEL_INPUT_WIDTH_PX)
        )
        val savedModelInputHeight = servicePreferences.getInt(
            EXTRA_MODEL_INPUT_HEIGHT,
            minOf(savedHeight, MAX_MODEL_INPUT_HEIGHT_PX)
        )

        cameraWidthPx = (intent?.getIntExtra(EXTRA_WIDTH, savedWidth)
            ?: savedWidth).coerceIn(MIN_WIDTH_PX, MAX_WIDTH_PX)
        cameraHeightPx = (intent?.getIntExtra(EXTRA_HEIGHT, savedHeight)
            ?: savedHeight).coerceIn(MIN_HEIGHT_PX, MAX_HEIGHT_PX)
        maxHands = (intent?.getIntExtra(EXTRA_MAX_HANDS, savedMaxHands)
            ?: savedMaxHands).coerceIn(1, 2)
        minimumInferenceIntervalMs = (intent?.getLongExtra(EXTRA_INTERVAL_MS, savedInterval)
            ?: savedInterval).coerceIn(0L, 1_000L)
        preferGpuDelegate = intent?.getBooleanExtra(EXTRA_PREFER_GPU, savedPreferGpuDelegate)
            ?: savedPreferGpuDelegate
        modelInputWidthPx = (intent?.getIntExtra(EXTRA_MODEL_INPUT_WIDTH, savedModelInputWidth)
            ?: savedModelInputWidth).coerceIn(1, MAX_MODEL_INPUT_WIDTH_PX)
            .coerceAtMost(cameraWidthPx)
        modelInputHeightPx = (intent?.getIntExtra(EXTRA_MODEL_INPUT_HEIGHT, savedModelInputHeight)
            ?: savedModelInputHeight).coerceIn(1, MAX_MODEL_INPUT_HEIGHT_PX)
            .coerceAtMost(cameraHeightPx)

        if (intent?.action == ACTION_GAME_TRACKING) {
            // Reserve the Adreno for the foreground game. Keep both hands and the
            // selected lens, and limit CameraX conversion and bitmap copy work.
            cameraWidthPx = minOf(cameraWidthPx, 320)
            cameraHeightPx = minOf(cameraHeightPx, 240)
            modelInputWidthPx = minOf(modelInputWidthPx, cameraWidthPx)
            modelInputHeightPx = minOf(modelInputHeightPx, cameraHeightPx)
            minimumInferenceIntervalMs = minOf(minimumInferenceIntervalMs, 33L)
            preferGpuDelegate = false
            return
        }

        servicePreferences.edit()
            .putInt(EXTRA_WIDTH, cameraWidthPx)
            .putInt(EXTRA_HEIGHT, cameraHeightPx)
            .putInt(EXTRA_MAX_HANDS, maxHands)
            .putLong(EXTRA_INTERVAL_MS, minimumInferenceIntervalMs)
            .putBoolean(EXTRA_PREFER_GPU, preferGpuDelegate)
            .putInt(EXTRA_MODEL_INPUT_WIDTH, modelInputWidthPx)
            .putInt(EXTRA_MODEL_INPUT_HEIGHT, modelInputHeightPx)
            .apply()
    }

    /**
     * Loads optional RTMPose asynchronously. MediaPipe remains the detector and fallback;
     * LITERT_CUSTOM becomes selectable only after a successful GPU graph warm-up.
     */
    private fun startRtmposeRefinement() {
        if (!rtmposeRefinementEnabled || !activeOrPending) return
        if (!RtmposeModelStore.isPresent(applicationContext)) {
            Log.w(TAG, "RTMPose refinement enabled, but no verified model is installed.")
            EndXrTrackingInputBridge.updateProviderAvailability(
                TrackingProviderId.LITERT_CUSTOM,
                TrackingProviderAvailability.PLANNED
            )
            return
        }
        if (rtmposeRefinementCoordinator != null || rtmposeLiteRtRunner != null) return

        val runner = RtmposeLiteRtRunner(applicationContext)
        rtmposeLiteRtRunner = runner
        runner.initialize { result ->
            mainHandler.post {
                if (!activeOrPending || !rtmposeRefinementEnabled || rtmposeLiteRtRunner !== runner) {
                    runner.close()
                    return@post
                }
                result.fold(
                    onSuccess = { info ->
                        rtmposeRefinementCoordinator = RtmposeHandRefinementCoordinator(runner)
                        EndXrTrackingInputBridge.updateProviderAvailability(
                            TrackingProviderId.LITERT_CUSTOM,
                            TrackingProviderAvailability.EXPERIMENTAL
                        )
                        Log.i(
                            TAG,
                            "RTMPose GPU ready; isolated p50=${info.benchmark.p50Milliseconds}ms, " +
                                "p95=${info.benchmark.p95Milliseconds}ms"
                        )
                        updateNotification("MediaPipe + RTMPose · экспериментальное уточнение рук")
                    },
                    onFailure = { error ->
                        rtmposeRefinementCoordinator = null
                        rtmposeLiteRtRunner = null
                        runner.close()
                        EndXrTrackingInputBridge.updateProviderAvailability(
                            TrackingProviderId.LITERT_CUSTOM,
                            TrackingProviderAvailability.PLANNED
                        )
                        Log.w(TAG, "RTMPose GPU unavailable; MediaPipe remains active", error)
                        updateNotification("MediaPipe работает · LiteRT GPU недоступен")
                    }
                )
            }
        }
    }

    private fun stopRtmposeRefinement() {
        rtmposeRefinementCoordinator?.close()
        rtmposeRefinementCoordinator = null
        rtmposeLiteRtRunner?.close()
        rtmposeLiteRtRunner = null
        EndXrTrackingInputBridge.updateProviderAvailability(
            TrackingProviderId.LITERT_CUSTOM,
            TrackingProviderAvailability.PLANNED
        )
        if (activeOrPending) updateNotification("MediaPipe работает · RTMPose выключен")
    }

    private fun publishMediaPipeFrame(frame: HandTrackingFrame) {
        EndXrTrackingInputBridge.publish(TrackingProviderId.MEDIAPIPE, frame)
    }

    private fun publishRefinementResult(
        result: Result<RtmposeRefinementOutcome>,
        fallbackFrame: HandTrackingFrame
    ) {
        result.fold(
            onSuccess = { outcome ->
                // This is a hybrid provider, not a pure RTMPose provider. A coordinator
                // result is always published under LITERT_CUSTOM, even when one or all
                // crops were skipped: those hands deliberately retain their MediaPipe
                // landmarks. This keeps MANUAL hybrid mode live and publishes empty-hand
                // frames too, so old controller poses are cleared without waiting for TTL.
                EndXrTrackingInputBridge.publish(
                    providerId = TrackingProviderId.LITERT_CUSTOM,
                    frame = outcome.frame,
                    qualityScore = outcome.roiQualityScore
                        ?: RtmposeHandRefinementCoordinator.DEFAULT_DETECTOR_CONFIDENCE
                )
            },
            onFailure = { error ->
                // A failed refinement pipeline is a provider failure, not a successful
                // hybrid observation. Only AUTO may choose MediaPipe independently.
                Log.w(TAG, "RTMPose frame failed; retaining MediaPipe output", error)
                publishMediaPipeFrame(fallbackFrame)
            }
        )
    }

    private fun startCamera() {
        recoveryInProgress = false
        cameraStartAttemptAtMs = SystemClock.uptimeMillis()
        EndXrHandTrackingDiagnostics.markStarting()
        val generation = ++cameraGeneration
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "Camera permission is not granted")
            activeOrPending = false
            EndXrHandTrackingDiagnostics.markError("Camera permission is not granted")
            stopSelf()
            return
        }

        val providerFuture = ProcessCameraProvider.getInstance(applicationContext)
        providerFuture.addListener({
            if (!activeOrPending || generation != cameraGeneration) return@addListener
            var newTracker: HandLandmarkerController? = null
            try {
                val provider = providerFuture.get()
                // Persistent tracking follows the same explicit opt-in policy as Sandbox.
                // A null START_STICKY restart reads the saved preference; it never defaults to selfie.
                val cameraSelection = HandCameraPreference.resolve(this@EndXrHandTrackingService, provider)
                val useFrontCamera = cameraSelection.isFrontCamera
                val selector = cameraSelection.selector
                EndXrHandTrackingDiagnostics.cameraSelected(useFrontCamera)

                analysisUseCase?.clearAnalyzer()
                analysisUseCase?.let { oldUseCase ->
                    runCatching { provider.unbind(oldUseCase) }
                }
                handTracker?.close()
                handTracker = null

                // Construct the GPU delegate on the exact executor that CameraX will
                // use for analyzer callbacks. MediaPipe's Android GPU delegate is thread-affine.
                newTracker = cameraExecutor.submit<HandLandmarkerController> {
                    HandLandmarkerController(
                        context = applicationContext,
                        mirrorFrontCamera = useFrontCamera,
                        onFrame = { frame ->
                            if (activeOrPending && generation == cameraGeneration) {
                                val refinementActive =
                                    rtmposeRefinementEnabled && rtmposeRefinementCoordinator != null
                                if (refinementActive) {
                                    // The hybrid provider must stay live even when this frame
                                    // cannot be cropped (the GPU is busy, the source pixels were
                                    // unavailable, or MediaPipe found no landmarks to refine).
                                    // Such a frame is still a valid MediaPipe observation; only
                                    // its 2D points were not refined by RTMPose.
                                    EndXrTrackingInputBridge.publish(
                                        providerId = TrackingProviderId.LITERT_CUSTOM,
                                        frame = frame,
                                        qualityScore = RtmposeHandRefinementCoordinator.DEFAULT_DETECTOR_CONFIDENCE
                                    )
                                } else {
                                    publishMediaPipeFrame(frame)
                                }
                            }
                        },
                        shouldCaptureSourceFrame = { frame ->
                            frame.hands.isNotEmpty() &&
                                rtmposeRefinementEnabled &&
                                rtmposeRefinementCoordinator?.canAcceptFrame() == true
                        },
                        onFrameWithSource = { frame, sourceArgb, rawWidth, rawHeight, rotationDegrees ->
                            if (activeOrPending && generation == cameraGeneration) {
                                val coordinator = rtmposeRefinementCoordinator
                                if (coordinator == null) {
                                    publishMediaPipeFrame(frame)
                                } else {
                                    val accepted = coordinator.refine(
                                        frame = frame,
                                        sourceArgb = sourceArgb,
                                        rawWidthPx = rawWidth,
                                        rawHeightPx = rawHeight,
                                        sourceRotationDegrees = rotationDegrees
                                    ) { outcome ->
                                        if (activeOrPending && generation == cameraGeneration) {
                                            publishRefinementResult(outcome, frame)
                                        }
                                    }
                                    if (!accepted) publishMediaPipeFrame(frame)
                                }
                            }
                        },
                        onError = { message ->
                            if (activeOrPending && generation == cameraGeneration) {
                                Log.e(TAG, "MediaPipe foreground tracking error: $message")
                                EndXrInputSnapshotStore.clear()
                                mainHandler.post {
                                    if (activeOrPending && generation == cameraGeneration) {
                                        EndXrHandTrackingDiagnostics.markError(message)
                                        requestCameraRecovery("MediaPipe task error: $message")
                                    }
                                }
                            }
                        },
                        maxHands = maxHands,
                        minimumInferenceIntervalMs = minimumInferenceIntervalMs,
                        outputWidthPx = modelInputWidthPx,
                        outputHeightPx = modelInputHeightPx,
                        onMetrics = { snapshot ->
                            if (activeOrPending && generation == cameraGeneration) {
                                EndXrHandTrackingDiagnostics.updateMetrics(snapshot)
                            }
                        },
                        preferredDelegate = if (preferGpuDelegate) Delegate.GPU else Delegate.CPU,
                        ownerExecutor = cameraExecutor
                    )
                }.get()
                val trackerForAnalyzer = checkNotNull(newTracker)

                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(android.util.Size(cameraWidthPx, cameraHeightPx))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                    .also { useCase ->
                        useCase.setAnalyzer(cameraExecutor) { frame ->
                            if (activeOrPending && generation == cameraGeneration) {
                                trackerForAnalyzer.analyze(frame)
                            } else {
                                frame.close()
                            }
                        }
                    }

                // Sandbox releases its Activity-bound camera use case before starting
                // this service. CameraX then binds this independent LifecycleOwner.
                provider.unbindAll()
                cameraProvider = provider
                handTracker = newTracker
                newTracker = null
                analysisUseCase = analysis
                provider.bindToLifecycle(this, selector, analysis)
                // Start the inference-stall window only after CameraX is actually bound.
                cameraStartAttemptAtMs = SystemClock.uptimeMillis()
                EndXrHandTrackingDiagnostics.markRunning()

                Log.i(
                    TAG,
                    "Persistent hand tracking active: " + cameraWidthPx + "x" +
                        cameraHeightPx + ", hands=" + maxHands +
                        ", lens=" + (if (useFrontCamera) "front (user enabled)" else "back") +
                        ", model=" + modelInputWidthPx + "x" + modelInputHeightPx +
                        ", delegatePreference=" + (if (preferGpuDelegate) "GPU" else "CPU") +
                        ", interval=" + minimumInferenceIntervalMs + "ms"
                )
                updateNotification("MediaPipe работает · руки передаются в EndXR")
            } catch (error: Exception) {
                newTracker?.close()
                handTracker?.close()
                handTracker = null
                analysisUseCase?.clearAnalyzer()
                analysisUseCase = null
                if (generation == cameraGeneration && activeOrPending) {
                    val message = error.message ?: "Could not bind CameraX."
                    EndXrHandTrackingDiagnostics.markError(message)
                    Log.e(TAG, "Could not bind CameraX to EndXR foreground service", error)
                    EndXrInputSnapshotStore.clear()
                    requestCameraRecovery("CameraX start failed: $message")
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * Checks whether the camera pipeline is still producing MediaPipe results.
     * An empty hand list is still a healthy result: this watchdog measures callback
     * progress, not whether the user happens to keep a hand in view.
     */
    private fun checkTrackingHealth() {
        if (!activeOrPending || recoveryInProgress) return
        val nowMs = SystemClock.uptimeMillis()
        val state = EndXrHandTrackingDiagnostics.currentState()
        when (state) {
            "running" -> {
                val latestResultAtMs = maxOf(
                    cameraStartAttemptAtMs,
                    EndXrHandTrackingDiagnostics.latestHandFrameReceivedAtMs()
                )
                if (nowMs - latestResultAtMs >= INFERENCE_STALL_TIMEOUT_MS) {
                    requestCameraRecovery(
                        "No MediaPipe result for ${nowMs - latestResultAtMs}ms"
                    )
                } else {
                    recoveryPolicy.observeHealthy(nowMs)
                }
            }
            "starting", "binding" -> {
                if (nowMs - cameraStartAttemptAtMs >= CAMERA_START_TIMEOUT_MS) {
                    requestCameraRecovery(
                        "Camera pipeline did not reach running state within ${CAMERA_START_TIMEOUT_MS}ms"
                    )
                }
            }
        }
    }

    /**
     * Retires the current camera generation before retrying. Every callback and analyzer
     * from the old generation is ignored, so stale results cannot overwrite recovered input.
     */
    private fun requestCameraRecovery(reason: String) {
        if (!activeOrPending || recoveryInProgress) return
        val nowMs = SystemClock.uptimeMillis()
        val retry = recoveryPolicy.nextRetry(nowMs)
        if (retry == null) {
            val message = "Hand tracking recovery exhausted after ${recoveryPolicy.maxAttempts} attempts: $reason"
            EndXrHandTrackingDiagnostics.markError(message)
            Log.e(TAG, message)
            EndXrInputSnapshotStore.clear()
            activeOrPending = false
            recoveryInProgress = false
            mainHandler.removeCallbacks(trackingWatchdog)
            updateNotification("Трекинг остановлен · не удалось восстановить камеру")
            stopSelf()
            return
        }

        recoveryInProgress = true
        // Invalidate callbacks immediately, before the delayed rebind begins.
        cameraGeneration += 1L
        EndXrHandTrackingDiagnostics.markRecovering(
            reason = reason,
            attempt = retry.attempt,
            maxAttempts = recoveryPolicy.maxAttempts
        )
        EndXrInputSnapshotStore.clear()
        Log.w(
            TAG,
            "Restarting camera/MediaPipe pipeline (attempt ${retry.attempt}/${recoveryPolicy.maxAttempts}) in ${retry.delayMs}ms: $reason"
        )
        updateNotification("Восстанавливаем трекинг · попытка ${retry.attempt}/${recoveryPolicy.maxAttempts}")

        val recoveryRunnable = Runnable {
            pendingRecoveryRunnable = null
            if (!activeOrPending) {
                recoveryInProgress = false
                return@Runnable
            }
            recoveryInProgress = false
            startCamera()
        }
        pendingRecoveryRunnable = recoveryRunnable
        mainHandler.postDelayed(recoveryRunnable, retry.delayMs)
    }

    private fun cancelPendingRecovery() {
        pendingRecoveryRunnable?.let(mainHandler::removeCallbacks)
        pendingRecoveryRunnable = null
        recoveryInProgress = false
    }

    private fun startHeadOrientationTracking() {
        val sensor = rotationSensor
        if (sensor == null) {
            Log.w(TAG, "No rotation-vector sensor is available; external head orientation stays inactive.")
            EndXrInputSnapshotStore.publishHeadOrientation(0f, 0f, 0f, 0f)
            return
        }
        val registered = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        if (!registered) {
            Log.w(TAG, "Could not register the phone rotation-vector sensor.")
            EndXrInputSnapshotStore.publishHeadOrientation(0f, 0f, 0f, 0f)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR &&
            event.sensor.type != Sensor.TYPE_GAME_ROTATION_VECTOR
        ) return
        SensorManager.getRotationMatrixFromVector(deviceRotationScratch, event.values)
        val displayRotation = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        val remapped = when (displayRotation) {
            Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(
                deviceRotationScratch,
                SensorManager.AXIS_Y,
                SensorManager.AXIS_MINUS_X,
                displayRotationScratch
            )
            Surface.ROTATION_180 -> SensorManager.remapCoordinateSystem(
                deviceRotationScratch,
                SensorManager.AXIS_MINUS_X,
                SensorManager.AXIS_MINUS_Y,
                displayRotationScratch
            )
            Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(
                deviceRotationScratch,
                SensorManager.AXIS_MINUS_Y,
                SensorManager.AXIS_X,
                displayRotationScratch
            )
            else -> {
                System.arraycopy(deviceRotationScratch, 0, displayRotationScratch, 0, 9)
                true
            }
        }
        if (remapped && PhoneVrMath.rotationMatrixToQuaternion(displayRotationScratch, quaternionScratch)) {
            EndXrInputSnapshotStore.publishHeadOrientation(
                quaternionScratch[0], quaternionScratch[1], quaternionScratch[2], quaternionScratch[3]
            )
        } else {
            SensorManager.getQuaternionFromVector(quaternionScratch, event.values)
            EndXrInputSnapshotStore.publishHeadOrientation(
                quaternionScratch[1], quaternionScratch[2], quaternionScratch[3], quaternionScratch[0]
            )
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun buildNotification(message: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            STOP_REQUEST_CODE,
            createStopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("QuestPhoneXR · EndXR")
            .setContentText(message)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Остановить",
                stopIntent
            )
            .build()
    }

    private fun updateNotification(message: String) {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "EndXR hand tracking",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Camera hand tracking for an external XR game."
                setShowBadge(false)
            }
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeOrPending = false
        if (managedGameToken != null && managedGameToken == gameCameraOwner) gameCameraOwner = null
        mainHandler.removeCallbacks(trackingWatchdog)
        cancelPendingRecovery()
        EndXrHandTrackingDiagnostics.markStopped()
        sensorManager.unregisterListener(this)
        cameraGeneration += 1L
        analysisUseCase?.clearAnalyzer()
        analysisUseCase?.let { useCase ->
            runCatching { cameraProvider?.unbind(useCase) }
        }
        analysisUseCase = null
        handTracker?.close()
        handTracker = null
        stopRtmposeRefinement()
        cameraExecutor.shutdown()
        EndXrInputSnapshotStore.clear()

        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "EndXR-HandService"
        private const val CHANNEL_ID = "endxr_hand_tracking"
        private const val NOTIFICATION_ID = 7412
        private const val STOP_REQUEST_CODE = 7413
        private const val PREFERENCES_NAME = "endxr_hand_tracking_service"

        private const val ACTION_STOP = "com.noyclic.questphonexr.action.STOP_ENDXR_HANDS"
        private const val ACTION_UPDATE_INTERVAL = "com.noyclic.questphonexr.action.UPDATE_ENDXR_INTERVAL"
        private const val ACTION_UPDATE_RTMPOSE_REFINEMENT =
            "com.noyclic.questphonexr.action.UPDATE_RTMPOSE_REFINEMENT"
        private const val EXTRA_RTMPOSE_REFINEMENT_ENABLED = "endxr.rtmpose.refinement.enabled"
        private const val KEY_RTMPOSE_REFINEMENT_ENABLED = "rtmpose_refinement_enabled"
        private const val EXTRA_GAME_CAMERA_TOKEN = "endxr.camera.game_scope"
        private const val EXTRA_WIDTH = "endxr.camera.width"
        private const val EXTRA_HEIGHT = "endxr.camera.height"
        private const val EXTRA_MAX_HANDS = "endxr.camera.max_hands"
        private const val EXTRA_INTERVAL_MS = "endxr.camera.interval_ms"
        private const val EXTRA_PREFER_GPU = "endxr.mediapipe.prefer_gpu"
        private const val EXTRA_MODEL_INPUT_WIDTH = "endxr.model.input_width"
        private const val EXTRA_MODEL_INPUT_HEIGHT = "endxr.model.input_height"

        private const val DEFAULT_WIDTH_PX = 320
        private const val DEFAULT_HEIGHT_PX = 240
        private const val DEFAULT_MAX_HANDS = 2
        private const val DEFAULT_INFERENCE_INTERVAL_MS = 100L
        private const val MIN_WIDTH_PX = 160
        private const val MAX_WIDTH_PX = 1280
        private const val MIN_HEIGHT_PX = 120
        private const val MAX_HEIGHT_PX = 960
        private const val MAX_MODEL_INPUT_WIDTH_PX = 480
        private const val MAX_MODEL_INPUT_HEIGHT_PX = 360
        private const val WATCHDOG_POLL_INTERVAL_MS = 100L
        private const val INFERENCE_STALL_TIMEOUT_MS = 2_500L
        private const val CAMERA_START_TIMEOUT_MS = 8_000L

        @Volatile private var activeOrPending = false
        @Volatile private var gameCameraOwner: String? = null

        private const val ACTION_GAME_TRACKING = "com.noyclic.questphonexr.action.GAME_TRACKING"
        @Volatile private var gameProfileActive = false

        private fun usesGameProfile(): Boolean = Build.MODEL.equals("23124RA7EO", ignoreCase = true)

        fun canReuseForGame(): Boolean = isRunning() &&
            (!usesGameProfile() || gameProfileActive) && diagnosticState() == "running"

        fun isRunning(): Boolean = activeOrPending

        fun isRtmposeRefinementEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_RTMPOSE_REFINEMENT_ENABLED, false)

        /**
         * Saves the opt-in mode. Enabling is rejected until the pinned model has been verified.
         * If the background camera service is already active, its optional runner is started or
         * stopped without restarting the MediaPipe camera graph.
         */
        fun setRtmposeRefinementEnabled(context: Context, enabled: Boolean): Boolean {
            if (enabled && !RtmposeModelStore.isPresent(context)) return false
            context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_RTMPOSE_REFINEMENT_ENABLED, enabled)
                .apply()
            if (isRunning()) {
                val updateIntent = Intent(context, EndXrHandTrackingService::class.java)
                    .setAction(ACTION_UPDATE_RTMPOSE_REFINEMENT)
                    .putExtra(EXTRA_RTMPOSE_REFINEMENT_ENABLED, enabled)
                runCatching { context.startService(updateIntent) }
                    .onFailure { Log.w(TAG, "Could not update live refinement", it) }
            }
            return true
        }

        /** Restarts the user-configured camera pipeline with its last saved settings. */
        fun createGameLaunchIntent(context: Context, gameToken: String?): Intent {
            activeOrPending = true
            gameCameraOwner = gameToken
            return Intent(context, EndXrHandTrackingService::class.java).apply {
                if (usesGameProfile()) action = ACTION_GAME_TRACKING
                gameToken?.let { putExtra(EXTRA_GAME_CAMERA_TOKEN, it) }
            }
        }

        /** Only the launch that opened the camera may stop its temporary service. */
        fun stopGameCamera(context: Context, gameToken: String) {
            if (gameCameraOwner != gameToken) return
            gameCameraOwner = null
            activeOrPending = false
            context.stopService(Intent(context, EndXrHandTrackingService::class.java))
        }

        fun diagnosticReport(): String = EndXrHandTrackingDiagnostics.report()

        fun diagnosticState(): String = EndXrHandTrackingDiagnostics.currentState()

        fun diagnosticFps(): Float = EndXrHandTrackingDiagnostics.latestFps()

        fun diagnosticMetrics(): HandTrackingMetricsSnapshot = EndXrHandTrackingDiagnostics.currentMetrics()

        fun diagnosticLastError(): String = EndXrHandTrackingDiagnostics.currentError()

        fun latestFrame(): HandTrackingFrame = EndXrHandTrackingDiagnostics.latestHandFrame()

        fun latestFrameReceivedAtMs(): Long = EndXrHandTrackingDiagnostics.latestHandFrameReceivedAtMs()

        fun diagnosticHandCount(): Int = EndXrHandTrackingDiagnostics.latestHands()

        fun markStartFailed(message: String? = null) {
            activeOrPending = false
            if (!message.isNullOrBlank()) {
                EndXrHandTrackingDiagnostics.markError(message)
            }
        }

        fun createStartIntent(
            context: Context,
            widthPx: Int,
            heightPx: Int,
            maxHands: Int,
            minimumInferenceIntervalMs: Long,
            modelInputWidthPx: Int = minOf(widthPx, MAX_MODEL_INPUT_WIDTH_PX),
            modelInputHeightPx: Int = minOf(heightPx, MAX_MODEL_INPUT_HEIGHT_PX),
            preferGpuDelegate: Boolean = true
        ): Intent {
            activeOrPending = true
            gameCameraOwner = null
            return Intent(context, EndXrHandTrackingService::class.java).apply {
                putExtra(EXTRA_WIDTH, widthPx)
                putExtra(EXTRA_HEIGHT, heightPx)
                putExtra(EXTRA_MAX_HANDS, maxHands)
                putExtra(EXTRA_INTERVAL_MS, minimumInferenceIntervalMs)
                putExtra(EXTRA_PREFER_GPU, preferGpuDelegate)
                putExtra(
                    EXTRA_MODEL_INPUT_WIDTH,
                    modelInputWidthPx.coerceIn(1, MAX_MODEL_INPUT_WIDTH_PX).coerceAtMost(widthPx)
                )
                putExtra(
                    EXTRA_MODEL_INPUT_HEIGHT,
                    modelInputHeightPx.coerceIn(1, MAX_MODEL_INPUT_HEIGHT_PX).coerceAtMost(heightPx)
                )
            }
        }

        fun updateInferenceInterval(context: Context, intervalMs: Long) {
            val intent = Intent(context, EndXrHandTrackingService::class.java)
                .setAction(ACTION_UPDATE_INTERVAL)
                .putExtra(EXTRA_INTERVAL_MS, intervalMs.coerceIn(0L, 1_000L))
            runCatching { context.startService(intent) }
                .onFailure { Log.w(TAG, "Could not update live tracking interval", it) }
        }

        fun createStopIntent(context: Context): Intent =
            Intent(context, EndXrHandTrackingService::class.java).setAction(ACTION_STOP)
    }
}
