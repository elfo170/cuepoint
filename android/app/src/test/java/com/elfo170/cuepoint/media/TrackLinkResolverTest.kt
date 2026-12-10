package com.elfo170.cuepoint.media

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** URN → link pela página pública do player embutido (issue #11), sem rede de verdade. */
class TrackLinkResolverTest {
    private val page = """<html><head><meta charset="UTF-8"><link rel="canonical" href="https://soundcloud.com/fixture-artist/deep-groove"><title>SoundCloud Widget</title></head><body></body></html>"""

    private fun head(inner: String, body: String = "") = "<html><head><title>x</title>$inner</head><body>$body</body></html>"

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
        assertEquals(LinkLookup.Failed, TrackLinkResolver { HttpText(200, head("")) }.lookup("soundcloud:tracks:1"))
    }

    @Test
    fun canonicalOnlyAcceptsTrackLinks() {
        fun c(tag: String) = TrackLinkResolver.canonical(head(tag))
        assertEquals("https://soundcloud.com/a/b", c("""<link href="https://soundcloud.com/a/b?si=x&amp;y=1" rel="canonical">"""))
        assertEquals("https://soundcloud.com/a-1/b_2", c("""<link rel='canonical' href='https://soundcloud.com/a-1/b_2'>"""))
        assertNull(c("""<link rel="canonical" href="https://soundcloud.com/a">"""))
        assertNull(c("""<link rel="canonical" href="https://soundcloud.com/a/sets/b">"""))
        assertNull(c("""<link rel="canonical" href="https://soundcloud.com/discover/b">"""))
        assertNull(c("""<link rel="canonical" href="https://example.com/a/b">"""))
        assertNull(c("""<link rel="stylesheet" href="https://soundcloud.com/a/b">"""))
        // segmentos estranhos não viram link de faixa
        assertNull(c("""<link rel="canonical" href="https://soundcloud.com/a/..">"""))
        assertNull(c("""<link rel="canonical" href="https://soundcloud.com/a/%2e%2e">"""))
    }

    @Test
    fun canonicalIgnoresFakesInScriptsCommentsAttributesAndBody() {
        val real = """<link rel="canonical" href="https://soundcloud.com/fixture-artist/deep-groove">"""
        val fake = "https://soundcloud.com/other-artist/other-track"
        // o canônico falso vem antes do verdadeiro, em cada esconderijo
        for (hidden in listOf(
            """<script>var t = '<link rel="canonical" href="$fake">';</script>""",
            """<!-- <link rel="canonical" href="$fake"> -->""",
            """<link data-rel="canonical" href="$fake">""",
            """<link rel="canonicalish" href="$fake">""",
        )) {
            assertEquals(hidden, "https://soundcloud.com/fixture-artist/deep-groove", TrackLinkResolver.canonical(head(hidden + real)))
        }
        // só no <body>, ou sem <head>: nada
        assertNull(TrackLinkResolver.canonical(head("", body = real)))
        assertNull(TrackLinkResolver.canonical(real))
        // dois canônicos diferentes no <head>: ambíguo, nada
        assertNull(TrackLinkResolver.canonical(head(real + """<link rel="canonical" href="$fake">""")))
    }
}
