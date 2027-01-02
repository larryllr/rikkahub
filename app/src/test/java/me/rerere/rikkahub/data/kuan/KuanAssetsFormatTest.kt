package me.rerere.rikkahub.data.kuan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KuanAssetsFormatTest {
    @Test
    fun `detectSupportedImageMime accepts jpeg png gif and rejects heic and webp`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 0, 0)
        assertEquals("image/jpeg", detectSupportedImageMime(jpeg, jpeg.size))

        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0)
        assertEquals("image/png", detectSupportedImageMime(png, png.size))

        val gif = "GIF89a......".toByteArray(Charsets.US_ASCII)
        assertEquals("image/gif", detectSupportedImageMime(gif, gif.size))

        val heic = byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'h'.code.toByte(), 'e'.code.toByte(), 'i'.code.toByte(), 'c'.code.toByte())
        assertNull(detectSupportedImageMime(heic, heic.size))

        val webp = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(Charsets.ISO_8859_1)
        assertNull(detectSupportedImageMime(webp, webp.size))
    }
}
