package org.publicphoneverifier.android

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Reads only a user-selected SAF content URI carrying an explicit read grant. */
internal object SelectedDocumentInput {
    private const val BUFFER_SIZE = 8 * 1024

    fun requireGrantedContentUri(result: Intent?): Uri {
        requireNotNull(result) { "DOCUMENT_RESULT_MISSING" }
        require(result.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) { "DOCUMENT_READ_GRANT_MISSING" }
        val uri = result.data
        require(uri != null && uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank()) {
            "DOCUMENT_URI_INVALID"
        }
        return uri
    }

    fun readBounded(context: Context, uri: Uri, limitBytes: Int): ByteArray {
        require(limitBytes > 0) { "DOCUMENT_SIZE_LIMIT_INVALID" }
        val input = context.contentResolver.openInputStream(uri) ?: error("DOCUMENT_OPEN_FAILED")
        return input.use { readStreamBounded(it, limitBytes) }
    }

    internal fun readStreamBounded(input: InputStream, limitBytes: Int): ByteArray {
        require(limitBytes > 0) { "DOCUMENT_SIZE_LIMIT_INVALID" }
        val out = ByteArrayOutputStream(minOf(limitBytes, BUFFER_SIZE))
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0
        while (true) {
            val count = input.read(buffer, 0, minOf(buffer.size, limitBytes - total + 1))
            if (count < 0) return out.toByteArray()
            total = Math.addExact(total, count)
            require(total <= limitBytes) { "DOCUMENT_SIZE_LIMIT_EXCEEDED" }
            out.write(buffer, 0, count)
        }
    }
}
