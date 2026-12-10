package com.elfo170.cuepoint.media

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** URN → link pela página pública do player embutido (issue #11), sem rede de verdade. */
class TrackLinkResolverTest {
    private val page = """<html><head><meta charset="UTF-8"><link rel="canonical" href="https://soundcloud.com/fixture-artist/deep-groove"><title>SoundCloud Widget</title>"""

    @Test
    fun asksTheWidgetPageForTheTrackIdWithoutAnyKey() = runTest {
        val asked = mutableListOf<String>()
        val r = TrackLinkResolver { asked += it; HttpText(200, page) }
        assertEquals(LinkLookup.Found("https://soundcloud.com/fixture-artist/deep-groove"), r.lookup("soundcloud:tracks:123"))
        assertEquals(listOf("https://w.soundcloud.com/player/?url=https%3A%2F%2Fapi.soundcloud.com%2Ftracks%2F123"), asked)
        // nenhuma credencial no pedido
        assertTrue(asked.none { "client_id" in it || "oauth" in it.lowercase() || "token" in it })
    }

    @Test
    fun deletedOrPrivateTrackIsGone() = runTest {
        assertEquals(LinkLookup.Gone, TrackLinkResolver { HttpText(404, "") }.lookup("soundcloud:tracks:1"))
        assertEquals(LinkLookup.Gone, TrackLinkResolver { HttpText(410, "") }.lookup("soundcloud:tracks:1"))
        // URN que não é de faixa: não há o que buscar (nem pede à rede)
        assertEquals(LinkLookup.Gone, TrackLinkResolver { error("não deveria pedir") }.lookup("soundcloud:playlists:5"))
    }

    @Test
    fun networkAndServerProblemsAreTemporary() = runTest {
        assertEquals(LinkLookup.Failed, TrackLinkResolver { throw java.io.IOException("offline") }.lookup("soundcloud:tracks:1"))
        assertEquals(LinkLookup.Failed, TrackLinkResolver { HttpText(429, "") }.lookup("soundcloud:tracks:1"))
        assertEquals(LinkLookup.Failed, TrackLinkResolver { HttpText(503, "") }.lookup("soundcloud:tracks:1"))
        // a página mudou e não traz mais o link: tenta de novo depois, não grava nada errado
        assertEquals(LinkLookup.Failed, TrackLinkResolver { HttpText(200, "<html></html>") }.lookup("soundcloud:tracks:1"))
    }

    @Test
    fun canonicalOnlyAcceptsTrackLinks() {
        assertEquals("https://soundcloud.com/a/b", TrackLinkResolver.canonical("""<link href="https://soundcloud.com/a/b?si=x&amp;y=1" rel="canonical">"""))
        assertNull(TrackLinkResolver.canonical("""<link rel="canonical" href="https://soundcloud.com/a">"""))
        assertNull(TrackLinkResolver.canonical("""<link rel="canonical" href="https://soundcloud.com/a/sets/b">"""))
        assertNull(TrackLinkResolver.canonical("""<link rel="canonical" href="https://example.com/a/b">"""))
        assertNull(TrackLinkResolver.canonical("""<link rel="stylesheet" href="https://soundcloud.com/a/b">"""))
    }
}
