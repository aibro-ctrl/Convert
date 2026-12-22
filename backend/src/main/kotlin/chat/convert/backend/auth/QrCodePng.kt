package chat.convert.backend.auth

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater

/** Server-side QR PNG rendering (ZXing) with a dependency-free PNG encoder (headless-safe). */
object QrCodePng {
    fun base64(text: String, size: Int = 320): String {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 1,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
        return Base64.getEncoder().encodeToString(png(matrix.width, matrix.height) { x, y -> matrix.get(x, y) })
    }

    private fun png(width: Int, height: Int, dark: (Int, Int) -> Boolean): ByteArray {
        // 8-bit grayscale, filter byte 0 per scanline. Black = 0, white = 255.
        val raw = ByteArray((width + 1) * height)
        var offset = 0
        for (y in 0 until height) {
            raw[offset++] = 0
            for (x in 0 until width) raw[offset++] = if (dark(x, y)) 0 else 255.toByte()
        }
        val compressed = ByteArray(raw.size + 64)
        val deflater = Deflater(9)
        deflater.setInput(raw)
        deflater.finish()
        val length = deflater.deflate(compressed)
        deflater.end()
        val idat = compressed.copyOf(length)

        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream().apply {
            writeInt(width); writeInt(height)
            write(8) // bit depth
            write(0) // grayscale
            write(0); write(0); write(0)
        }.toByteArray()
        chunk(out, "IHDR", ihdr)
        chunk(out, "IDAT", idat)
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        out.writeInt(data.size)
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
        out.writeInt(crc)
    }

    private fun ByteArrayOutputStream.writeInt(value: Int) {
        write((value ushr 24) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }
}
