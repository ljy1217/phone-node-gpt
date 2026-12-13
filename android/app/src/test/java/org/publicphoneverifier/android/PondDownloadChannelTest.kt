package org.publicphoneverifier.android

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Test

class PondDownloadChannelTest {
    @Test
    fun downloadPageUsesTheStablePondHttpsAddress() {
        val uri = URI(PondDownloadChannel.DOWNLOAD_PAGE)

        assertEquals("https", uri.scheme)
        assertEquals("pond-mobile1-download.vercel.app", uri.host)
        assertEquals("/download", uri.path)
    }
}
