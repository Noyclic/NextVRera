package com.noyclic.questphonexr.tracking

import kotlin.math.floor

/**
 * Reusable RGB input writer for top-down hand models.
 *
 * The source is an ARGB_8888 pixel array, such as one filled by Bitmap.getPixels(). The
 * destination is interleaved RGB float data in the 0..255 range. LiteRT's TensorBuffer
 * performs model-specific quantization when writeFloat() is used; do not hard-code an
 * int8 zero point here.
 *
 * The caller owns both arrays and should reuse them across frames to avoid per-frame
 * allocations. This class performs no Android Bitmap or CameraX work.
 */
object HandRoiRgbPreprocessor {

    fun writeRgbFloat(
        sourceArgb: IntArray,
        crop: HandRoiCrop,
        outputWidthPx: Int,
        outputHeightPx: Int,
        destinationRgb: FloatArray,
        sourceRotationDegrees: Int = 0
    ): Boolean {
        val rotation = normalizeRightAngleRotation(sourceRotationDegrees) ?: return false
        if (outputWidthPx <= 0 || outputHeightPx <= 0) return false
        val rawWidth = rawWidthFor(crop, rotation)
        val rawHeight = rawHeightFor(crop, rotation)
        val requiredSourcePixels = rawWidth.toLong() * rawHeight.toLong()
        val outputPixels = outputWidthPx.toLong() * outputHeightPx.toLong()
        if (requiredSourcePixels > sourceArgb.size.toLong() ||
            outputPixels > destinationRgb.size.toLong() / CHANNELS_PER_PIXEL
        ) return false

        val cropRight = crop.leftPx + crop.sizePx - 1
        val cropBottom = crop.topPx + crop.sizePx - 1
        var outputIndex = 0
        for (outputY in 0 until outputHeightPx) {
            val sourceY = (
                crop.topPx + (outputY + 0.5f) * crop.sizePx / outputHeightPx.toFloat() - 0.5f
                ).coerceIn(crop.topPx.toFloat(), cropBottom.toFloat())
            val y0 = floor(sourceY).toInt().coerceIn(crop.topPx, cropBottom)
            val y1 = (y0 + 1).coerceAtMost(cropBottom)
            val yWeight = (sourceY - y0).coerceIn(0f, 1f)
            for (outputX in 0 until outputWidthPx) {
                val sourceX = (
                    crop.leftPx + (outputX + 0.5f) * crop.sizePx / outputWidthPx.toFloat() - 0.5f
                    ).coerceIn(crop.leftPx.toFloat(), cropRight.toFloat())
                val x0 = floor(sourceX).toInt().coerceIn(crop.leftPx, cropRight)
                val x1 = (x0 + 1).coerceAtMost(cropRight)
                val xWeight = (sourceX - x0).coerceIn(0f, 1f)
                val topLeft = argbAtRotated(
                    sourceArgb, rawWidth, rawHeight, x0, y0, rotation
                )
                val topRight = argbAtRotated(
                    sourceArgb, rawWidth, rawHeight, x1, y0, rotation
                )
                val bottomLeft = argbAtRotated(
                    sourceArgb, rawWidth, rawHeight, x0, y1, rotation
                )
                val bottomRight = argbAtRotated(
                    sourceArgb, rawWidth, rawHeight, x1, y1, rotation
                )
                destinationRgb[outputIndex++] = interpolateChannel(
                    topLeft ushr 16 and 0xff, topRight ushr 16 and 0xff,
                    bottomLeft ushr 16 and 0xff, bottomRight ushr 16 and 0xff,
                    xWeight, yWeight
                )
                destinationRgb[outputIndex++] = interpolateChannel(
                    topLeft ushr 8 and 0xff, topRight ushr 8 and 0xff,
                    bottomLeft ushr 8 and 0xff, bottomRight ushr 8 and 0xff,
                    xWeight, yWeight
                )
                destinationRgb[outputIndex++] = interpolateChannel(
                    topLeft and 0xff, topRight and 0xff,
                    bottomLeft and 0xff, bottomRight and 0xff,
                    xWeight, yWeight
                )
            }
        }
        return true
    }

    /** Writes ImageNet-normalized RGB NCHW values, sampling raw CameraX pixels at any right-angle rotation. */
    fun writeRtmposeImageNetNchwFloat(
        sourceArgb: IntArray,
        crop: HandRoiCrop,
        outputSizePx: Int,
        destinationNchw: FloatArray,
        sourceRotationDegrees: Int = 0
    ): Boolean {
        val rotation = normalizeRightAngleRotation(sourceRotationDegrees) ?: return false
        if (outputSizePx <= 0) return false
        val rawWidth = rawWidthFor(crop, rotation)
        val rawHeight = rawHeightFor(crop, rotation)
        val requiredSourcePixels = rawWidth.toLong() * rawHeight.toLong()
        val planeSizeLong = outputSizePx.toLong() * outputSizePx.toLong()
        if (requiredSourcePixels > sourceArgb.size.toLong() ||
            planeSizeLong > destinationNchw.size.toLong() / CHANNELS_PER_PIXEL
        ) return false

        val planeSize = planeSizeLong.toInt()
        // Raw camera addresses are affine for right-angle rotations. Resolve the
        // origin and two strides once, rather than mapping four neighbours per pixel.
        val origin = when (rotation) {
            90 -> (rawHeight - 1) * rawWidth
            180 -> requiredSourcePixels.toInt() - 1
            270 -> rawWidth - 1
            else -> 0
        }
        val stepX = when (rotation) {
            90 -> -rawWidth
            180 -> -1
            270 -> rawWidth
            else -> 1
        }
        val stepY = when (rotation) {
            90 -> 1
            180 -> -rawWidth
            270 -> -1
            else -> rawWidth
        }
        val cropRight = crop.leftPx + crop.sizePx - 1
        val cropBottom = crop.topPx + crop.sizePx - 1
        for (outputY in 0 until outputSizePx) {
            val sourceY = (
                crop.topPx + (outputY + 0.5f) * crop.sizePx / outputSizePx.toFloat() - 0.5f
                ).coerceIn(crop.topPx.toFloat(), cropBottom.toFloat())
            // Coordinates are already clamped to a nonnegative crop, so truncation equals floor.
            val y0 = sourceY.toInt().coerceIn(crop.topPx, cropBottom)
            val y1 = (y0 + 1).coerceAtMost(cropBottom)
            val yWeight = (sourceY - y0).coerceIn(0f, 1f)
            val row0 = origin + y0 * stepY
            val row1 = origin + y1 * stepY
            for (outputX in 0 until outputSizePx) {
                val sourceX = (
                    crop.leftPx + (outputX + 0.5f) * crop.sizePx / outputSizePx.toFloat() - 0.5f
                    ).coerceIn(crop.leftPx.toFloat(), cropRight.toFloat())
                val x0 = sourceX.toInt().coerceIn(crop.leftPx, cropRight)
                val x1 = (x0 + 1).coerceAtMost(cropRight)
                val xWeight = (sourceX - x0).coerceIn(0f, 1f)
                val col0 = x0 * stepX
                val col1 = x1 * stepX
                val topLeft = sourceArgb[row0 + col0]
                val topRight = sourceArgb[row0 + col1]
                val bottomLeft = sourceArgb[row1 + col0]
                val bottomRight = sourceArgb[row1 + col1]
                val pixelIndex = outputY * outputSizePx + outputX
                val red = interpolateChannel(
                    topLeft ushr 16 and 0xff, topRight ushr 16 and 0xff,
                    bottomLeft ushr 16 and 0xff, bottomRight ushr 16 and 0xff,
                    xWeight, yWeight
                )
                val green = interpolateChannel(
                    topLeft ushr 8 and 0xff, topRight ushr 8 and 0xff,
                    bottomLeft ushr 8 and 0xff, bottomRight ushr 8 and 0xff,
                    xWeight, yWeight
                )
                val blue = interpolateChannel(
                    topLeft and 0xff, topRight and 0xff,
                    bottomLeft and 0xff, bottomRight and 0xff,
                    xWeight, yWeight
                )
                destinationNchw[pixelIndex] = (red - RTMPOSE_MEAN_R) / RTMPOSE_STD_R
                destinationNchw[planeSize + pixelIndex] = (green - RTMPOSE_MEAN_G) / RTMPOSE_STD_G
                destinationNchw[2 * planeSize + pixelIndex] = (blue - RTMPOSE_MEAN_B) / RTMPOSE_STD_B
            }
        }
        return true
    }

    private fun rawWidthFor(crop: HandRoiCrop, rotation: Int): Int =
        when (rotation) {
            0, 180 -> crop.sourceWidthPx
            90, 270 -> crop.sourceHeightPx
            else -> error("Unsupported source rotation: $rotation")
        }

    private fun rawHeightFor(crop: HandRoiCrop, rotation: Int): Int =
        when (rotation) {
            0, 180 -> crop.sourceHeightPx
            90, 270 -> crop.sourceWidthPx
            else -> error("Unsupported source rotation: $rotation")
        }

    private fun argbAtRotated(
        sourceArgb: IntArray,
        rawWidth: Int,
        rawHeight: Int,
        rotatedX: Int,
        rotatedY: Int,
        rotation: Int
    ): Int {
        val rawX: Int
        val rawY: Int
        when (rotation) {
            0 -> {
                rawX = rotatedX
                rawY = rotatedY
            }
            90 -> {
                rawX = rotatedY
                rawY = rawHeight - 1 - rotatedX
            }
            180 -> {
                rawX = rawWidth - 1 - rotatedX
                rawY = rawHeight - 1 - rotatedY
            }
            270 -> {
                rawX = rawWidth - 1 - rotatedY
                rawY = rotatedX
            }
            else -> error("Unsupported source rotation: $rotation")
        }
        return sourceArgb[rawY * rawWidth + rawX]
    }

    private fun interpolateChannel(
        topLeft: Int,
        topRight: Int,
        bottomLeft: Int,
        bottomRight: Int,
        xWeight: Float,
        yWeight: Float
    ): Float {
        val top = topLeft + (topRight - topLeft) * xWeight
        val bottom = bottomLeft + (bottomRight - bottomLeft) * xWeight
        return top + (bottom - top) * yWeight
    }

    private const val CHANNELS_PER_PIXEL = 3
    private const val RTMPOSE_MEAN_R = 123.675f
    private const val RTMPOSE_MEAN_G = 116.28f
    private const val RTMPOSE_MEAN_B = 103.53f
    private const val RTMPOSE_STD_R = 58.395f
    private const val RTMPOSE_STD_G = 57.12f
    private const val RTMPOSE_STD_B = 57.375f
}
