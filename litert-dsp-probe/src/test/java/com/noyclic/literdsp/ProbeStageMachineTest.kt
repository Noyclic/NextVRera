package com.noyclic.literdsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ProbeStageMachineTest {
    @Test
    fun strictDspPathRequiresDelegateBeforeInterpreterConstruction() {
        val machine = ProbeStageMachine(ProbeMode.STRICT_QNN_DSP, elapsedRealtimeNanos = { 10L })
        driveStrictToModelComplete(machine)
        val history = machine.historySnapshot()
        assertTrue(history.indexOf(ProbeStage.QNN_DELEGATE_CREATED) < history.indexOf(ProbeStage.DELEGATE_REGISTERED))
        assertTrue(history.indexOf(ProbeStage.DELEGATE_REGISTERED) < history.indexOf(ProbeStage.INTERPRETER_CONSTRUCTING))
        assertEquals(ProbeStage.MODEL_COMPLETE, machine.current())
        val history = machine.historySnapshot()
        assertTrue(history.indexOf(ProbeStage.MODEL_TENSOR_PREFLIGHT) < history.indexOf(ProbeStage.QNN_OPTIONS_PREPARING))
        assertTrue(history.indexOf(ProbeStage.MODEL_TENSOR_PREFLIGHT_COMPLETE) < history.indexOf(ProbeStage.QNN_OPTIONS_PREPARING))
    }

    @Test
    fun cpuReferencePathCannotEnterQnnStages() {
        val machine = ProbeStageMachine(ProbeMode.CPU_REFERENCE_CONTROL, elapsedRealtimeNanos = { 1L })
        machine.advance(ProbeStage.SESSION_STARTED)
        machine.advance(ProbeStage.PREFLIGHT)
        machine.advance(ProbeStage.MODEL_VERIFIED)
        machine.advance(ProbeStage.ENVIRONMENT_CAPTURED)
        assertThrows(IllegalArgumentException::class.java) {
            machine.advance(ProbeStage.QNN_OPTIONS_PREPARING)
        }
        assertFalse(machine.historySnapshot().contains(ProbeStage.QNN_OPTIONS_PREPARING))
    }

    @Test
    fun referencePathHasItsOwnInterpreterConstructionStage() {
        val machine = ProbeStageMachine(ProbeMode.CPU_REFERENCE_CONTROL, elapsedRealtimeNanos = { 1L })
        machine.advance(ProbeStage.SESSION_STARTED)
        machine.advance(ProbeStage.PREFLIGHT)
        machine.advance(ProbeStage.MODEL_VERIFIED)
        machine.advance(ProbeStage.ENVIRONMENT_CAPTURED)
        machine.advance(ProbeStage.REFERENCE_INTERPRETER_CONSTRUCTING)
        machine.advance(ProbeStage.REFERENCE_INTERPRETER_CREATED)
        machine.advance(ProbeStage.TENSOR_VALIDATION)
        machine.advance(ProbeStage.INPUT_PREPARATION)
        machine.advance(ProbeStage.WARMUP)
        machine.advance(ProbeStage.MEASUREMENT)
        machine.advance(ProbeStage.MODEL_COMPLETE)
        assertEquals(ProbeStage.MODEL_COMPLETE, machine.current())
    }

    @Test
    fun failureIsTerminalAndCannotBeOverwrittenBySuccess() {
        val machine = ProbeStageMachine(ProbeMode.STRICT_QNN_DSP, elapsedRealtimeNanos = { 10L })
        machine.advance(ProbeStage.SESSION_STARTED)
        machine.fail("native crash stage")
        assertEquals(ProbeStage.FAILED, machine.current())
        assertThrows(IllegalArgumentException::class.java) {
            machine.advance(ProbeStage.PREFLIGHT)
        }
        machine.fail("duplicate failure")
        assertEquals(ProbeStage.FAILED, machine.current())
    }

    @Test
    fun eventSequenceIsMonotonicAndRecordsModeAndElapsedTime() {
        val events = mutableListOf<ProbeEvent>()
        var tick = 100L
        val machine = ProbeStageMachine(
            mode = ProbeMode.STRICT_QNN_DSP,
            elapsedRealtimeNanos = { tick++ },
            onEvent = { event -> events.add(event); Unit }
        )
        machine.advance(ProbeStage.SESSION_STARTED, "first")
        machine.advance(ProbeStage.PREFLIGHT, "second")
        assertEquals(listOf(1L, 2L), events.map { it.sequence })
        assertTrue(events.all { it.mode == ProbeMode.STRICT_QNN_DSP })
        assertTrue(events[1].elapsedRealtimeNanos >= events[0].elapsedRealtimeNanos)
    }

    @Test
    fun strictPathCompletesAndClosesResourcesInOrder() {
        val machine = ProbeStageMachine(ProbeMode.STRICT_QNN_DSP, elapsedRealtimeNanos = { 10L })
        driveStrictToModelComplete(machine)
        machine.advance(ProbeStage.CLOSING)
        machine.advance(ProbeStage.CLOSED)
        assertEquals(ProbeStage.CLOSED, machine.current())
    }

    private fun driveStrictToModelComplete(machine: ProbeStageMachine) {
        listOf(
            ProbeStage.SESSION_STARTED,
            ProbeStage.PREFLIGHT,
            ProbeStage.MODEL_VERIFIED,
            ProbeStage.ENVIRONMENT_CAPTURED,
            ProbeStage.MODEL_TENSOR_PREFLIGHT,
            ProbeStage.MODEL_TENSOR_PREFLIGHT_COMPLETE,
            ProbeStage.QNN_OPTIONS_PREPARING,
            ProbeStage.QNN_DELEGATE_CONSTRUCTING,
            ProbeStage.QNN_DELEGATE_CREATED,
            ProbeStage.DELEGATE_REGISTERING,
            ProbeStage.DELEGATE_REGISTERED,
            ProbeStage.INTERPRETER_CONSTRUCTING,
            ProbeStage.INTERPRETER_CREATED,
            ProbeStage.TENSOR_VALIDATION,
            ProbeStage.INPUT_PREPARATION,
            ProbeStage.WARMUP,
            ProbeStage.MEASUREMENT,
            ProbeStage.MODEL_COMPLETE
        ).forEach(machine::advance)
    }
}
