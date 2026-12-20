package cc.noharry.agent.appserver.a2ui

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WebPicturesTest {
    @Test
    fun remotePictureUrlRejectsNonHttpsAndLocalAddresses() {
        assertNull(remotePictureUrl("http://example.com/a.jpg"))
        assertNull(remotePictureUrl("https://localhost/a.jpg"))
        assertNull(remotePictureUrl("https://127.0.0.1/a.jpg"))
        assertNull(remotePictureUrl("https://10.0.0.1/a.jpg"))
        assertNotNull(remotePictureUrl("https://example.com/photo.jpg"))
    }

    @Test
    fun pagePicturesExtractsOgImageFirst() {
        val html = """<html><head><meta property="og:image" content="https://cdn.example.com/cover.jpg"></head><body><img src="/pic.jpg"></body></html>"""
        val urls = pagePictures(html, "https://example.com/page".toHttpUrl())
        assertEquals(listOf("https://cdn.example.com/cover.jpg", "https://example.com/pic.jpg"), urls)
    }
}
