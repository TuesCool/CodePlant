package com.codeplant.portal.toolbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class AnimatedGifEncoderTest {

    @Test
    fun encode_createsValidGif89aWithLoopAndTrailer() {
        val w = 16
        val h = 16
        val frame1 = IntArray(w * h) { 0xFFFF0000.toInt() }
        val frame2 = IntArray(w * h) { 0xFF00FF00.toInt() }

        val bytes = AnimatedGifEncoder.encode(
            listOf(
                AnimatedGifEncoder.GifFrame(w, h, frame1, delayMs = 400),
                AnimatedGifEncoder.GifFrame(w, h, frame2, delayMs = 400),
            ),
            loopCount = 0,
        )

        val header = String(bytes.copyOfRange(0, 6), StandardCharsets.US_ASCII)
        assertEquals("GIF89a", header)
        assertEquals(0x3B.toByte(), bytes.last())
        val rawStr = String(bytes, StandardCharsets.ISO_8859_1)
        assertTrue(rawStr.contains("NETSCAPE2.0"))
    }
}
