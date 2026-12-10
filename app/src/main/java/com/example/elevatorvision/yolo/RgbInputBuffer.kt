package com.example.elevatorvision.yolo

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One detector owns this storage; detect() serializes both pixel writes and inference. */
internal class RgbInputBuffer(pixelCount: Int) {
    val pixels = IntArray(pixelCount)
    private val buffer = ByteBuffer.allocateDirect(pixelCount * 3 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())

    fun write(): ByteBuffer {
        buffer.rewind()
        for (pixel in pixels) {
            buffer.putFloat(((pixel shr 16) and 0xFF) / 255f)
            buffer.putFloat(((pixel shr 8) and 0xFF) / 255f)
            buffer.putFloat((pixel and 0xFF) / 255f)
        }
        buffer.rewind()
        return buffer
    }
}
