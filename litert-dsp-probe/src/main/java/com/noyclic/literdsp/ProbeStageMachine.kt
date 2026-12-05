package com.noyclic.literdsp

import java.time.Instant

/**
 * Enforces a monotonic diagnostic sequence. It is not a backend controller and never selects a
 * fallback. Each mode has its own legal path; a CPU reference run cannot transition into QNN.
 */
class ProbeStageMachine(
    private val mode: ProbeMode,
    private val elapsedRealtimeNanos: () -> Long = System::nanoTime,
    private val onEvent: (ProbeEvent) -> Unit = {}
) {
    private val lock = Any()
    private var current = ProbeStage.IDLE
    private var sequence = 0L
    private val startedAtNanos = elapsedRealtimeNanos()
    private val history = mutableListOf(ProbeStage.IDLE)

    fun current(): ProbeStage = synchronized(lock) { current }

    fun historySnapshot(): List<ProbeStage> = synchronized(lock) { history.toList() }

    fun advance(next: ProbeStage, message: String = "") {
        synchronized(lock) {
            requireTransition(current, next)
            current = next
            history += next
            emitLocked(next, message)
        }
    }

    fun fail(message: String) {
        synchronized(lock) {
            if (current == ProbeStage.FAILED || current == ProbeStage.CLOSED) return
            current = ProbeStage.FAILED
            history += ProbeStage.FAILED
            emitLocked(ProbeStage.FAILED, message)
        }
    }

    private fun emitLocked(stage: ProbeStage, message: String) {
        sequence += 1
        val now = elapsedRealtimeNanos()
        onEvent(
            ProbeEvent(
                sequence = sequence,
                timestamp = Instant.now(),
                elapsedRealtimeNanos = (now - startedAtNanos).coerceAtLeast(0L),
                stage = stage,
                message = message.take(DiagnosticLimits.MAX_JOURNAL_LINE_CHARS),
                mode = mode
            )
        )
    }

    private fun requireTransition(from: ProbeStage, to: ProbeStage) {
        require(to in allowedNext(from, mode)) {
            "Illegal ${mode.name} diagnostic transition: ${from.name} -> ${to.name}"
        }
    }

    companion object {
        internal fun allowedNext(from: ProbeStage, mode: ProbeMode): Set<ProbeStage> {
            if (from == ProbeStage.FAILED || from == ProbeStage.CLOSED) return emptySet()
            return when (from) {
                ProbeStage.IDLE -> setOf(ProbeStage.SESSION_STARTED)
                ProbeStage.SESSION_STARTED -> setOf(ProbeStage.PREFLIGHT)
                ProbeStage.PREFLIGHT -> setOf(ProbeStage.MODEL_VERIFIED)
                ProbeStage.MODEL_VERIFIED -> setOf(ProbeStage.ENVIRONMENT_CAPTURED)
                ProbeStage.ENVIRONMENT_CAPTURED -> if (mode == ProbeMode.CPU_REFERENCE_CONTROL) {
                    setOf(ProbeStage.REFERENCE_INTERPRETER_CONSTRUCTING)
                } else {
                    setOf(ProbeStage.MODEL_TENSOR_PREFLIGHT)
                }
                ProbeStage.MODEL_TENSOR_PREFLIGHT -> setOf(ProbeStage.MODEL_TENSOR_PREFLIGHT_COMPLETE)
                ProbeStage.MODEL_TENSOR_PREFLIGHT_COMPLETE -> setOf(ProbeStage.QNN_OPTIONS_PREPARING)
                ProbeStage.REFERENCE_INTERPRETER_CONSTRUCTING ->
                    setOf(ProbeStage.REFERENCE_INTERPRETER_CREATED)
                ProbeStage.REFERENCE_INTERPRETER_CREATED ->
                    setOf(ProbeStage.TENSOR_VALIDATION)
                ProbeStage.QNN_OPTIONS_PREPARING ->
                    setOf(ProbeStage.QNN_DELEGATE_CONSTRUCTING)
                ProbeStage.QNN_DELEGATE_CONSTRUCTING ->
                    setOf(ProbeStage.QNN_DELEGATE_CREATED)
                ProbeStage.QNN_DELEGATE_CREATED ->
                    setOf(ProbeStage.DELEGATE_REGISTERING)
                ProbeStage.DELEGATE_REGISTERING ->
                    setOf(ProbeStage.DELEGATE_REGISTERED)
                ProbeStage.DELEGATE_REGISTERED ->
                    setOf(ProbeStage.INTERPRETER_CONSTRUCTING)
                ProbeStage.INTERPRETER_CONSTRUCTING ->
                    setOf(ProbeStage.INTERPRETER_CREATED)
                ProbeStage.INTERPRETER_CREATED ->
                    setOf(ProbeStage.TENSOR_VALIDATION)
                ProbeStage.TENSOR_VALIDATION ->
                    setOf(ProbeStage.INPUT_PREPARATION)
                ProbeStage.INPUT_PREPARATION ->
                    setOf(ProbeStage.WARMUP)
                ProbeStage.WARMUP ->
                    setOf(ProbeStage.MEASUREMENT)
                ProbeStage.MEASUREMENT ->
                    setOf(ProbeStage.MODEL_COMPLETE)
                ProbeStage.MODEL_COMPLETE ->
                    setOf(ProbeStage.RUN_COMPLETE, ProbeStage.CLOSING)
                ProbeStage.RUN_COMPLETE ->
                    setOf(ProbeStage.CLOSING)
                ProbeStage.CLOSING -> setOf(ProbeStage.CLOSED)
                ProbeStage.FAILED -> setOf(ProbeStage.CLOSING, ProbeStage.CLOSED)
                else -> emptySet()
            }
        }
    }
}
