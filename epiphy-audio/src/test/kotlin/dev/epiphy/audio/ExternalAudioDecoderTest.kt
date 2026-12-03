// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
package dev.epiphy.audio

import dev.epiphy.audio.client.ExternalAudioDecoder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ExternalAudioDecoderTest {

    private fun buildStereoWav(sampleRate: Int, leftSample: Short, rightSample: Short, frames: Int): ByteArray {
        val dataSize = frames * 4
        val baos = ByteArrayOutputStream(44 + dataSize)
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt(36 + dataSize)
        hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
        hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
        hdr.putInt(16)
        hdr.putShort(1) // PCM
        hdr.putShort(2) // stereo
        hdr.putInt(sampleRate)
        hdr.putInt(sampleRate * 4)
        hdr.putShort(4)
        hdr.putShort(16)
        hdr.put("data".toByteArray(Charsets.US_ASCII))
        hdr.putInt(dataSize)
        baos.write(hdr.array())
        val body = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) {
            body.putShort(leftSample)
            body.putShort(rightSample)
        }
        baos.write(body.array())
        return baos.toByteArray()
    }

    @Test
    fun `decodes WAV and downmixes stereo to mono for 3D spatialization`() {
        val wav = buildStereoWav(44100, 1000, 3000, 16)
        val stereo = ExternalAudioDecoder.decodeBytes(wav, "test.wav", false)
        assertEquals(44100, stereo.sampleRate)
        assertEquals(2, stereo.channels)
        assertEquals(64, stereo.pcmBytes.size)

        val mono = ExternalAudioDecoder.decodeBytes(wav, "test.wav", true)
        assertEquals(44100, mono.sampleRate)
        assertEquals(1, mono.channels)
        assertEquals(32, mono.pcmBytes.size)
        val firstSample = ByteBuffer.wrap(mono.pcmBytes).order(ByteOrder.LITTLE_ENDIAN).short
        assertEquals(2000.toShort(), firstSample)
    }

    @Test
    fun `rejects unknown audio headers cleanly`() {
        assertThrows(IOException::class.java) {
            ExternalAudioDecoder.decodeBytes(byteArrayOf(1, 2, 3, 4, 5), "unknown.bin", false)
        }
    }
}
