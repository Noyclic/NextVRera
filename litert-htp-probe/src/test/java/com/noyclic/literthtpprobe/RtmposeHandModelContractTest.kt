package com.noyclic.literthtpprobe

import org.junit.Assert.assertThrows
import org.junit.Test

class RtmposeHandModelContractTest {
    private fun report(
        inputShape: List<Int> = listOf(1, 3, 256, 256),
        inputType: String = "INT8",
        outputShapes: List<List<Int>> = listOf(listOf(1, 21, 512), listOf(1, 21, 512)),
        outputTypes: List<String> = listOf("INT8", "INT8")
    ) = HtpReport(
        model = "rtmpose-hand-int8.tflite",
        inputs = listOf(TensorInfo(0, "input", inputShape, inputType, 196608)),
        outputs = outputShapes.mapIndexed { index, shape ->
            TensorInfo(index, "simcc_$index", shape, outputTypes[index], 21 * 512)
        },
        warmupMs = 1.0,
        medianMs = 1.0,
        p95Ms = 1.0
    )

    @Test
    fun acceptsExpectedInt8RtmposeHandTensorContract() {
        RtmposeHandModelContract.validate(report())
    }

    @Test
    fun acceptsUint8QuantizedInputAndOutputs() {
        RtmposeHandModelContract.validate(report(inputType = "UINT8", outputTypes = listOf("UINT8", "UINT8")))
    }

    @Test
    fun rejectsWrongInputLayoutOrResolution() {
        assertThrows(IllegalArgumentException::class.java) {
            RtmposeHandModelContract.validate(report(inputShape = listOf(1, 256, 256, 3)))
        }
    }

    @Test
    fun rejectsFloatInputOrOutput() {
        assertThrows(IllegalArgumentException::class.java) {
            RtmposeHandModelContract.validate(report(inputType = "FLOAT32"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RtmposeHandModelContract.validate(report(outputTypes = listOf("INT8", "FLOAT32")))
        }
    }

    @Test
    fun rejectsWrongSimccOutputCountOrShape() {
        val noSecond = report().copy(outputs = report().outputs.take(1))
        assertThrows(IllegalArgumentException::class.java) {
            RtmposeHandModelContract.validate(noSecond)
        }
        val wrongShape = report().copy(outputs = report().outputs.toMutableList().also {
            it[1] = it[1].copy(shape = listOf(1, 21, 256))
        })
        assertThrows(IllegalArgumentException::class.java) {
            RtmposeHandModelContract.validate(wrongShape)
        }
    }
}
