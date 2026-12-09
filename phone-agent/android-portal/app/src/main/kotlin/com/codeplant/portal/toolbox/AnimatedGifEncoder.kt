package com.codeplant.portal.toolbox

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin GIF89a animated GIF encoder (zero native JNI / zero external dependencies).
 * Uses a fast 256-entry RGB+Grayscale palette and compliant LZW compression with clear-code reset.
 */
object AnimatedGifEncoder {

    data class GifFrame(
        val width: Int,
        val height: Int,
        val argbPixels: IntArray,
        val delayMs: Int = 500,
    )

    private val palette = IntArray(256)

    init {
        // 6x7x6 uniform RGB cube (252 entries) + 4 pure grayscale entries = 256 colors
        var idx = 0
        for (r in 0..5) {
            for (g in 0..6) {
                for (b in 0..5) {
                    val rr = (r * 255) / 5
                    val gg = (g * 255) / 6
                    val bb = (b * 255) / 5
                    palette[idx++] = (rr shl 16) or (gg shl 8) or bb
                }
            }
        }
        val grays = intArrayOf(0x282828, 0x606060, 0x989898, 0xD0D0D0)
        for (g in grays) {
            palette[idx++] = g
        }
    }

    private fun mapRgbToPaletteIndex(argb: Int): Int {
        val a = (argb ushr 24) and 0xFF
        val r0 = (argb ushr 16) and 0xFF
        val g0 = (argb ushr 8) and 0xFF
        val b0 = argb and 0xFF
        // Blend transparent pixels onto dark neutral background
        val r = if (a < 255) (r0 * a) / 255 else r0
        val g = if (a < 255) (g0 * a) / 255 else g0
        val b = if (a < 255) (b0 * a) / 255 else b0
        val ri = ((r * 5 + 127) / 255).coerceIn(0, 5)
        val gi = ((g * 6 + 127) / 255).coerceIn(0, 6)
        val bi = ((b * 5 + 127) / 255).coerceIn(0, 5)
        return (ri * 42) + (gi * 6) + bi
    }

    fun encode(frames: List<GifFrame>, loopCount: Int = 0): ByteArray {
        require(frames.isNotEmpty()) { "At least 1 frame is required to encode GIF" }
        val width = frames[0].width.coerceAtLeast(1)
        val height = frames[0].height.coerceAtLeast(1)

        val out = ByteArrayOutputStream()

        // 1. GIF89a Header
        out.write("GIF89a".toByteArray(StandardCharsets.US_ASCII))

        // 2. Logical Screen Descriptor (Global Color Table flag=1, color res=7, sort=0, size=7 -> 256 colors => 0xF7)
        writeShortLE(out, width)
        writeShortLE(out, height)
        out.write(0xF7)
        out.write(0x00) // Background color index
        out.write(0x00) // Pixel aspect ratio

        // 3. Global Color Table (256 * 3 bytes)
        for (c in palette) {
            out.write((c ushr 16) and 0xFF)
            out.write((c ushr 8) and 0xFF)
            out.write(c and 0xFF)
        }

        // 4. Netscape 2.0 Looping Extension
        out.write(0x21)
        out.write(0xFF)
        out.write(11)
        out.write("NETSCAPE2.0".toByteArray(StandardCharsets.US_ASCII))
        out.write(3)
        out.write(1)
        writeShortLE(out, loopCount.coerceIn(0, 65535))
        out.write(0)

        // 5. Encode each frame
        for (frame in frames) {
            val delayCs = (frame.delayMs.coerceIn(40, 10_000) / 10).coerceAtLeast(4)
            // Graphic Control Extension
            out.write(0x21)
            out.write(0xF9)
            out.write(4)
            out.write(0x08) // Dispose: restore to previous / background (0x08 = 2 << 2)
            writeShortLE(out, delayCs)
            out.write(0x00) // Transparent color index (unused)
            out.write(0x00)

            // Image Descriptor
            out.write(0x2C)
            writeShortLE(out, 0)
            writeShortLE(out, 0)
            writeShortLE(out, width)
            writeShortLE(out, height)
            out.write(0x00) // No local color table

            val indices = ByteArray(width * height)
            val src = frame.argbPixels
            val limit = minOf(indices.size, src.size)
            for (i in 0 until limit) {
                indices[i] = mapRgbToPaletteIndex(src[i]).toByte()
            }
            writeLzwPixels(out, indices, 8)
        }

        // 6. GIF Trailer
        out.write(0x3B)
        return out.toByteArray()
    }

    private fun writeShortLE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    private fun writeLzwPixels(out: ByteArrayOutputStream, pixels: ByteArray, minCodeSize: Int) {
        out.write(minCodeSize)
        val clearCode = 1 shl minCodeSize
        val eofCode = clearCode + 1
        var codeSize = minCodeSize + 1
        var nextCode = eofCode + 1
        var maxCodeLimit = (1 shl codeSize) - 1

        // Flat open-addressing hash table for fast LZW dictionary lookup (prefix << 8 | k)
        val hashSize = 8192
        val hashKeys = IntArray(hashSize) { -1 }
        val hashVals = IntArray(hashSize)
        fun resetTable() {
            hashKeys.fill(-1)
            codeSize = minCodeSize + 1
            nextCode = eofCode + 1
            maxCodeLimit = (1 shl codeSize) - 1
        }

        val blockBuf = ByteArray(255)
        var blockLen = 0
        var bitBuf = 0
        var bitCount = 0

        fun flushBlock() {
            if (blockLen > 0) {
                out.write(blockLen)
                out.write(blockBuf, 0, blockLen)
                blockLen = 0
            }
        }

        fun emitCode(code: Int, width: Int) {
            bitBuf = bitBuf or (code shl bitCount)
            bitCount += width
            while (bitCount >= 8) {
                blockBuf[blockLen++] = (bitBuf and 0xFF).toByte()
                if (blockLen == 255) flushBlock()
                bitBuf = bitBuf ushr 8
                bitCount -= 8
            }
        }

        emitCode(clearCode, codeSize)
        if (pixels.isNotEmpty()) {
            var prefix = pixels[0].toInt() and 0xFF
            for (pIdx in 1 until pixels.size) {
                val c = pixels[pIdx].toInt() and 0xFF
                val key = (prefix shl 8) or c
                var slot = ((key * 2654435761L).toInt() ushr 19) and (hashSize - 1)
                var found = -1
                while (hashKeys[slot] != -1) {
                    if (hashKeys[slot] == key) {
                        found = hashVals[slot]
                        break
                    }
                    slot = (slot + 1) and (hashSize - 1)
                }

                if (found != -1) {
                    prefix = found
                } else {
                    emitCode(prefix, codeSize)
                    if (nextCode < 4096) {
                        hashKeys[slot] = key
                        hashVals[slot] = nextCode++
                        if (nextCode - 1 > maxCodeLimit && codeSize < 12) {
                            codeSize++
                            maxCodeLimit = (1 shl codeSize) - 1
                        }
                    } else {
                        emitCode(clearCode, codeSize)
                        resetTable()
                    }
                    prefix = c
                }
            }
            emitCode(prefix, codeSize)
        }
        emitCode(eofCode, codeSize)
        if (bitCount > 0) {
            blockBuf[blockLen++] = (bitBuf and 0xFF).toByte()
        }
        flushBlock()
        out.write(0x00) // Block terminator
    }
}
