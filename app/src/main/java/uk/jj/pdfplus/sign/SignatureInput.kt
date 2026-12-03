package uk.jj.pdfplus.sign

import com.artifex.mupdf.fitz.FitzInputStream
import java.io.InputStream

/** Normalise MuPDF's zero-length EOF to the Java InputStream contract. */
internal class SignatureInput(private val source: FitzInputStream) : InputStream() {
    private val single = ByteArray(1)

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (offset < 0 || length < 0 || offset > bytes.size - length) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        val count = source.read(bytes, offset, length)
        return if (count <= 0) -1 else count
    }

    override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
}
