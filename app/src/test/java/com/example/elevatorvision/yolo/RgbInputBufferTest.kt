package com.example.elevatorvision.yolo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class RgbInputBufferTest {
    @Test
    fun packsRgbInPixelOrderAndIgnoresAlpha() {
        val input = RgbInputBuffer(4)
        intArrayOf(0xFFFF0000.toInt(), 0x0000FF00, 0xFF0000FF.toInt(), 0x7F804020)
            .copyInto(input.pixels)
        val actual = input.write().asFloatBuffer()
        val expected = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 128/255f, 64/255f, 32/255f)
        for (i in expected.indices) assertEquals(expected[i], actual.get(i), 0f)
    }

    @Test
    fun nextFrameReusesAndFullyOverwritesTheInputFromPositionZero() {
        val input = RgbInputBuffer(2)
        input.pixels.fill(0xFFFFFFFF.toInt())
        val first = input.write()
        // Simulate a consumer advancing the buffer position between frames.
        first.position(first.capacity())
        input.pixels[0] = 0xFF000000.toInt()
        input.pixels[1] = 0xFF0000FF.toInt()
        val second = input.write()
        assertSame(first, second)
        assertEquals(0, second.position())
        assertEquals(24, second.remaining())
        val floats = second.asFloatBuffer()
        for (i in 0 until 5) assertEquals(0f, floats.get(i), 0f)
        assertEquals(1f, floats.get(5), 0f)
    }
}
