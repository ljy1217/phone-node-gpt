package org.publicphoneverifier.android

import android.content.Intent
import android.net.Uri
import org.junit.runner.RunWith
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream

@RunWith(RobolectricTestRunner::class)
class SelectedDocumentInputTest {
    @Test fun acceptsOnlyGrantedContentUris() {
        val selected = Intent().setData(Uri.parse("content://provider.example/document/123"))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals("provider.example", SelectedDocumentInput.requireGrantedContentUri(selected).authority)
    }

    @Test fun rejectsMissingResultUriOrReadGrant() {
        assertThrows(IllegalArgumentException::class.java) {
            SelectedDocumentInput.requireGrantedContentUri(null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SelectedDocumentInput.requireGrantedContentUri(Intent().setData(Uri.parse("content://provider.example/x")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SelectedDocumentInput.requireGrantedContentUri(Intent().setData(Uri.parse("file:///tmp/input.json"))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
        assertThrows(IllegalArgumentException::class.java) {
            SelectedDocumentInput.requireGrantedContentUri(Intent().setData(Uri.parse("content:///missing-authority"))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }

    @Test fun readsUpToLimitAndRejectsFirstExtraByte() {
        assertArrayEquals(byteArrayOf(1, 2, 3), SelectedDocumentInput.readStreamBounded(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 3))
        assertThrows(IllegalArgumentException::class.java) {
            SelectedDocumentInput.readStreamBounded(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), 3)
        }
    }
}
