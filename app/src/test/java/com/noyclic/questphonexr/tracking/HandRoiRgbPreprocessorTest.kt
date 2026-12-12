package com.noyclic.questphonexr.tracking

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandRoiRgbPreprocessorTest {

    @Test
    fun writesArgbPixelsAsInterleavedRgbFloatValues() {
        val source = intArrayOf(
            0xff112233.toInt(),
            0xff445566.toInt(),
            0xff778899.toInt(),
            0xffaabbcc.toInt()
        )
        val output = FloatArray(12)

        val success = HandRoiRgbPreprocessor.writeRgbFloat(
            sourceArgb = source,
            crop = HandRoiCrop(0, 0, 2, 2, 2),
            outputWidthPx = 2,
            outputHeightPx = 2,
            destinationRgb = output
        )

        assertTrue(success)
        assertArrayEquals(
            floatArrayOf(
                17f, 34f, 51f,
                68f, 85f, 102f,
                119f, 136f, 153f,
                170f, 187f, 204f
            ),
            output,
            0.001f
        )
    }

    @Test
    fun bilinearResizeSamplesTheCenterOfTheSelectedRoi() {
        val source = intArrayOf(
            0xff000000.toInt(), 0xff640000.toInt(),
            0xffc80000.toInt(), 0xffff0000.toInt()
        )
        val output = FloatArray(3)

        assertTrue(
            HandRoiRgbPreprocessor.writeRgbFloat(
                source,
                HandRoiCrop(0, 0, 2, 2, 2),
                1,
                1,
                output
            )
        )

        assertEquals(138.75f, output[0], 0.001f)
        assertEquals(0f, output[1], 0.001f)
        assertEquals(0f, output[2], 0.001f)
    }

    @Test
    fun readsOnlyTheRequestedSquareCrop() {
        val source = IntArray(16) { index ->
            val value = (index * 10).coerceAtMost(255)
            (0xff shl 24) or (value shl 16) or (value shl 8) or value
        }
        val output = FloatArray(2 * 2 * 3)

        assertTrue(
            HandRoiRgbPreprocessor.writeRgbFloat(
                source,
                HandRoiCrop(1, 1, 2, 4, 4),
                2,
                2,
                output
            )
        )
        assertArrayEquals(
            floatArrayOf(
                50f, 50f, 50f,
                60f, 60f, 60f,
                90f, 90f, 90f,
                100f, 100f, 100f
            ),
            output,
            0.001f
        )
    }

    @Test
    fun mapsNinetyDegreeRotatedCropIntoRawCameraPixelBuffer() {
        val source = intArrayOf(
            gray(1), gray(2),
            gray(3), gray(4),
            gray(5), gray(6)
        )
        val output = FloatArray(12)
        assertTrue(
            HandRoiRgbPreprocessor.writeRgbFloat(
                sourceArgb = source,
                crop = HandRoiCrop(0, 0, 2, 3, 2),
                outputWidthPx = 2,
                outputHeightPx = 2,
                destinationRgb = output,
                sourceRotationDegrees = 90
            )
        )
        assertArrayEquals(
            floatArrayOf(5f,5f,5f, 3f,3f,3f, 6f,6f,6f, 4f,4f,4f),
            output,
            0.001f
        )
    }

    @Test
    fun mapsTwoHundredSeventyDegreeRotatedNchwCropIntoRawCameraPixels() {
        val source = intArrayOf(
            gray(1), gray(2),
            gray(3), gray(4),
            gray(5), gray(6)
        )
        val output = FloatArray(12)
        assertTrue(
            HandRoiRgbPreprocessor.writeRtmposeImageNetNchwFloat(
                sourceArgb = source,
                crop = HandRoiCrop(0, 0, 2, 3, 2),
                outputSizePx = 2,
                destinationNchw = output,
                sourceRotationDegrees = 270
            )
        )
        floatArrayOf(2f,4f,1f,3f).forEachIndexed { index, value ->
            assertEquals((value - 123.675f) / 58.395f, output[index], 0.0001f)
        }
    }

    @Test
    fun rejectsUnsupportedCameraRotationBeforeWriting() {
        val output = FloatArray(12) { 7f }
        assertFalse(
            HandRoiRgbPreprocessor.writeRgbFloat(
                sourceArgb = IntArray(4),
                crop = HandRoiCrop(0, 0, 2, 2, 2),
                outputWidthPx = 2,
                outputHeightPx = 2,
                destinationRgb = output,
                sourceRotationDegrees = 45
            )
        )
        assertArrayEquals(FloatArray(12) { 7f }, output, 0f)
    }

    @Test
    fun rejectsInvalidDimensionsAndShortBuffersWithoutWriting() {
        val crop = HandRoiCrop(0, 0, 2, 2, 2)
        val output = FloatArray(12) { -1f }

        assertFalse(HandRoiRgbPreprocessor.writeRgbFloat(IntArray(3), crop, 2, 2, output))
        assertFalse(HandRoiRgbPreprocessor.writeRgbFloat(IntArray(4), crop, 0, 2, output))
        assertFalse(
            HandRoiRgbPreprocessor.writeRgbFloat(
                IntArray(4), crop, 2, 2, FloatArray(11)
            )
        )
        assertArrayEquals(FloatArray(12) { -1f }, output, 0f)
    }

    @Test
    fun writesRtmposeNchwImageNetNormalizedRgbPlanes() {
        val source = intArrayOf(0xff7b7480.toInt())
        val output = FloatArray(3)

        assertTrue(
            HandRoiRgbPreprocessor.writeRtmposeImageNetNchwFloat(
                sourceArgb = source,
                crop = HandRoiCrop(0, 0, 1, 1, 1),
                outputSizePx = 1,
                destinationNchw = output
            )
        )

        assertEquals((123f - 123.675f) / 58.395f, output[0], 0.00001f)
        assertEquals((116f - 116.28f) / 57.12f, output[1], 0.00001f)
        assertEquals((128f - 103.53f) / 57.375f, output[2], 0.00001f)
    }

    @Test
    fun writesNchwPlanesInRgbChannelOrderWithoutAllocatingTail() {
        val source = intArrayOf(
            0xff0a0b0c.toInt(),
            0xff141516.toInt(),
            0xff1e1f20.toInt(),
            0xff28292a.toInt()
        )
        val output = FloatArray(3 * 4 + 3) { -3f }

        assertTrue(
            HandRoiRgbPreprocessor.writeRtmposeImageNetNchwFloat(
                sourceArgb = source,
                crop = HandRoiCrop(0, 0, 2, 2, 2),
                outputSizePx = 2,
                destinationNchw = output
            )
        )

        val planeSize = 4
        assertEquals((10f - 123.675f) / 58.395f, output[0], 0.00001f)
        assertEquals((11f - 116.28f) / 57.12f, output[planeSize], 0.00001f)
        assertEquals((12f - 103.53f) / 57.375f, output[planeSize * 2], 0.00001f)
        assertEquals(-3f, output[planeSize * 3], 0f)
    }

    @Test
    fun rejectsTooSmallNchwBufferWithoutWriting() {
        val output = FloatArray(2) { 9f }
        assertFalse(
            HandRoiRgbPreprocessor.writeRtmposeImageNetNchwFloat(
                sourceArgb = intArrayOf(0xff000000.toInt()),
                crop = HandRoiCrop(0, 0, 1, 1, 1),
                outputSizePx = 1,
                destinationNchw = output
            )
        )
        assertArrayEquals(floatArrayOf(9f, 9f), output, 0f)
    }

    @Test
    fun preservesDestinationTailForLargerReusableBuffers() {
        val output = FloatArray(18) { -7f }
        val success = HandRoiRgbPreprocessor.writeRgbFloat(
            sourceArgb = intArrayOf(0xff010203.toInt()),
            crop = HandRoiCrop(0, 0, 1, 1, 1),
            outputWidthPx = 1,
            outputHeightPx = 1,
            destinationRgb = output
        )

        assertTrue(success)
        assertArrayEquals(floatArrayOf(1f, 2f, 3f), output.copyOfRange(0, 3), 0.001f)
        assertEquals(-7f, output[3], 0f)
    }
    @Test
    fun rejectsRgbDestinationSizeOverflowBeforeWriting() {
        val output = FloatArray(3) { -7f }
        assertFalse(
            HandRoiRgbPreprocessor.writeRgbFloat(
                intArrayOf(gray(1)), HandRoiCrop(0, 0, 1, 1, 1),
                Int.MAX_VALUE, Int.MAX_VALUE, output
            )
        )
        assertArrayEquals(FloatArray(3) { -7f }, output, 0f)
    }

    @Test
    fun nchwMatchesRgbReferenceForAllRotationsAndOffCenterCrop() {
        val source = IntArray(7 * 5) { i ->
            0xff000000.toInt() or (i * 7 shl 16) or (255 - i * 5 shl 8) or (i * 3)
        }
        val means = floatArrayOf(123.675f, 116.28f, 103.53f)
        val scales = floatArrayOf(58.395f, 57.12f, 57.375f)
        for (rotation in listOf(0, 90, 180, 270)) {
            val swapped = rotation == 90 || rotation == 270
            val crop = HandRoiCrop(1, 2, 3, if (swapped) 5 else 7, if (swapped) 7 else 5)
            for (size in listOf(1, 2, 3, 5, 11)) {
                val n = size * size
                val rgb = FloatArray(3 * n)
                val nchw = FloatArray(3 * n + 1) { -999f }
                assertTrue(HandRoiRgbPreprocessor.writeRgbFloat(source, crop, size, size, rgb, rotation))
                assertTrue(HandRoiRgbPreprocessor.writeRtmposeImageNetNchwFloat(source, crop, size, nchw, rotation))
                for (i in 0 until n) {
                    for (c in 0..2) assertEquals((rgb[3 * i + c] - means[c]) / scales[c], nchw[c * n + i], 0f)
                }
                assertEquals(-999f, nchw[3 * n], 0f)
            }
        }
    }

    private fun gray(value: Int): Int =
        (0xff shl 24) or (value shl 16) or (value shl 8) or value

}
