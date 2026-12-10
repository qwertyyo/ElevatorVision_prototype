package com.example.elevatorvision

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.RectF
import android.media.Image
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Run on Android: validates CameraX JNI conversion and bitmap ownership/rotation. */
@RunWith(AndroidJUnit4::class)
class ImageProcessingRegressionTest {
    @Test
    fun convertsPaddedInterleavedYuvWithoutSwappingColorsOrRetainingCameraMemory() {
        val proxy = PaddedYuvImage()
        val bitmap = ImageUtils.imageProxyToBitmap(proxy)
        assertEquals(8, bitmap.width)
        assertEquals(4, bitmap.height)
        val expected = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE)
        for (x in 0 until 8) {
            val actual = bitmap.getPixel(x, 1)
            val reference = expected[x / 2]
            assertEquals(Color.red(reference).toDouble(), Color.red(actual).toDouble(), 4.0)
            assertEquals(Color.green(reference).toDouble(), Color.green(actual).toDouble(), 4.0)
            assertEquals(Color.blue(reference).toDouble(), Color.blue(actual).toDouble(), 4.0)
        }
        val before = pixels(bitmap)
        proxy.close()
        assertArrayEquals(before, pixels(bitmap))
        bitmap.recycle()
    }

    @Test
    fun allQuarterTurnsMatchExistingCropMathAndPreserveTheRetainedFrame() {
        for ((width, height) in listOf(12 to 20, 20 to 12, 12 to 12)) {
            val frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val original = IntArray(width * height) { i -> Color.rgb((i*17)%256, (i*31)%256, (i*47)%256) }
            frame.setPixels(original, 0, width, 0, 0, width, height)
            for (rotation in listOf(0, 90, 180, 270)) {
                for (target in listOf(8, 12)) {
                    val size = minOf(width, height)
                    val left = (width-size)/2
                    val top = (height-size)/2
                    val crop = Bitmap.createBitmap(frame, left, top, size, size)
                    val turned = ImageUtils.rotateBitmap(crop, rotation)
                    val expected = Bitmap.createScaledBitmap(turned, target, target, true)
                    val actual = ImageUtils.prepareModelInputCenterCrop(frame, target, rotation)
                    assertFalse(frame.isRecycled)
                    assertFalse(actual.input.isRecycled)
                    assertArrayEquals(original, pixels(frame))
                    assertArrayEquals("${width}x$height rotation=$rotation target=$target", pixels(expected), pixels(actual.input))
                    assertEquals(CenterCropInfo(width, height, left, top, size, target, rotation), actual.cropInfo)
                    setOf(actual.input, expected, turned, crop).filter { it !== frame }.forEach { it.recycle() }
                }
            }
            frame.recycle()
        }
    }

    @Test
    fun letterboxRetainsEdgePixelsAndMapsBoxesBackFromEveryRotation() {
        val frame = Bitmap.createBitmap(6, 8, Bitmap.Config.ARGB_8888)
        frame.eraseColor(Color.BLUE)
        for (y in 0 until frame.height) {
            for (x in 0..1) frame.setPixel(x, y, Color.RED)
        }
        val rotations = mapOf(
            0 to (RectF(1f, 0f, 3f, 8f) to (0 to 1)),
            90 to (RectF(0f, 1f, 8f, 3f) to (1 to 0)),
            180 to (RectF(5f, 0f, 7f, 8f) to (7 to 1)),
            270 to (RectF(0f, 5f, 8f, 7f) to (1 to 7))
        )
        for ((rotation, positions) in rotations) {
            val (redBox, paddingPixel) = positions
            val prep = ImageUtils.prepareModelInputFullFrame(frame, 8, rotation)
            val (padX, padY) = paddingPixel
            assertEquals(Color.rgb(114, 114, 114), prep.input.getPixel(padX, padY))
            assertEquals(Color.RED, prep.input.getPixel(redBox.centerX().toInt(), redBox.centerY().toInt()))
            assertRect(RectF(0f, 0f, 2f, 8f), prep.cropInfo.modelToFrame(redBox))
            val wholeFrame = prep.cropInfo.modelContentBounds(rotated = true)
            assertRect(RectF(0f, 0f, 6f, 8f), prep.cropInfo.modelToFrame(wholeFrame))
            prep.input.recycle()
        }
        assertFalse(frame.isRecycled)
        frame.recycle()
    }

    @Test
    fun previousCaptureUsesItsOriginalCropAndRotation() {
        val legacy = CenterCropInfo(6, 8, 0, 1, 6, 8, 90)
        assertRect(RectF(1.5f, 2.5f, 4.5f, 5.5f), legacy.modelToFrame(RectF(2f, 2f, 6f, 6f)))
    }

    private fun assertRect(expected: RectF, actual: RectF) {
        assertEquals(expected.left, actual.left, 0.0001f)
        assertEquals(expected.top, actual.top, 0.0001f)
        assertEquals(expected.right, actual.right, 0.0001f)
        assertEquals(expected.bottom, actual.bottom, 0.0001f)
    }

    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    private class Plane(private val stride: Int, private val pixelStep: Int, val bytes: ByteBuffer) : ImageProxy.PlaneProxy {
        override fun getRowStride() = stride
        override fun getPixelStride() = pixelStep
        override fun getBuffer() = bytes
    }

    private class PaddedYuvImage : ImageProxy {
        private var rect = Rect(0, 0, 8, 4)
        private val y = Plane(12, 1, ByteBuffer.allocateDirect(12 * 4))
        private val u = Plane(10, 2, ByteBuffer.allocateDirect(10 * 2))
        private val v = Plane(10, 2, ByteBuffer.allocateDirect(10 * 2))

        init {
            val ys = intArrayOf(82, 145, 41, 235)
            val us = intArrayOf(90, 54, 240, 128)
            val vs = intArrayOf(240, 34, 110, 128)
            for (row in 0 until 4) for (col in 0 until 8) y.bytes.put(row * 12 + col, ys[col / 2].toByte())
            for (row in 0 until 2) for (col in 0 until 4) {
                u.bytes.put(row * 10 + col * 2, us[col].toByte())
                v.bytes.put(row * 10 + col * 2, vs[col].toByte())
            }
        }

        override fun getWidth() = 8
        override fun getHeight() = 4
        override fun getFormat() = ImageFormat.YUV_420_888
        override fun getCropRect() = rect
        override fun setCropRect(value: Rect?) { rect = value ?: Rect(0, 0, 8, 4) }
        override fun getPlanes(): Array<ImageProxy.PlaneProxy> = arrayOf(y, u, v)
        override fun getImageInfo(): ImageInfo = error("Conversion must not require image metadata")
        @ExperimentalGetImage
        override fun getImage(): Image? = null
        override fun close() {
            for (plane in listOf(y, u, v)) {
                for (i in 0 until plane.bytes.capacity()) plane.bytes.put(i, 0)
            }
        }
    }
}
