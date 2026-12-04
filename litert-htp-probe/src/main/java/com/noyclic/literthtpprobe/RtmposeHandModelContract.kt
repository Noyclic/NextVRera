package com.noyclic.literthtpprobe

/**
 * Rejects arbitrary TFLite models from the RTMPose-specific HTP test path.
 * This verifies tensor metadata only; it does not prove operator placement.
 */
object RtmposeHandModelContract {
    private val expectedInputShape = listOf(1, 3, 256, 256)
    private val expectedOutputShape = listOf(1, 21, 512)
    private val integerTypes = setOf("INT8", "UINT8")

    fun validate(report: HtpReport) {
        require(report.inputs.size == 1) {
            "RTMPose-M Hand expects exactly one input tensor; found \${report.inputs.size}."
        }
        val input = report.inputs.single()
        require(input.shape == expectedInputShape) {
            "RTMPose-M Hand input must be [1,3,256,256]; got \${input.shape}."
        }
        require(input.type in integerTypes) {
            "RTMPose-M Hand INT8 input must be INT8/UINT8; got \${input.type}."
        }
        require(report.outputs.size == 2) {
            "RTMPose-M Hand expects two SimCC outputs; found \${report.outputs.size}."
        }
        report.outputs.forEachIndexed { index, output ->
            require(output.shape == expectedOutputShape) {
                "RTMPose-M Hand SimCC output $index must be [1,21,512]; got \${output.shape}."
            }
            require(output.type in integerTypes) {
                "RTMPose-M Hand SimCC output $index must be INT8/UINT8; got \${output.type}."
            }
        }
    }
}
