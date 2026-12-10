package com.elfo170.cuepoint.media

import androidx.test.core.app.ApplicationProvider
import com.elfo170.cuepoint.core.EntityType
import com.elfo170.cuepoint.data.CuePointDatabase
import com.elfo170.cuepoint.data.Curation
import com.elfo170.cuepoint.data.Store
import com.elfo170.cuepoint.data.Track
import com.elfo170.cuepoint.data.TrackInput
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Fila de links das faixas que só têm o URN (issue #11). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TrackLinksTest {
    private lateinit var db: CuePointDatabase
    private lateinit var store: Store
    private lateinit var curation: Curation
    private var clock = 1_000_000L
    private var calls = 0
    private var answer: suspend () -> LinkLookup = { LinkLookup.Found(LINK) }
    private lateinit var links: TrackLinks

    @Before
    fun setUp() {
        db = CuePointDatabase.create(ApplicationProvider.getApplicationContext(), inMemory = true)
        store = Store(db)
        curation = Curation(store)
        val resolver = object : TrackLinkResolver() {
            override suspend fun lookup(urn: String): LinkLookup { calls++; return answer() }
        }
        links = TrackLinks(store, resolver) { clock }
    }

    @After
    fun tearDown() = db.close()

    /** Como a sessão de mídia do SoundCloud entrega: título, artista e URN, sem link. */
    private suspend fun likedFromMediaSession(): Track {
        val research = curation.createResearch("Latin Bass")
        val t = curation.ensureTrack(TrackInput("Deep Groove", "Fixture Artist", urn = "soundcloud:tracks:123", source = "mediasession"))
        curation.decide(t.id, research.id, true)
        assertNull(t.url)
        return t
    }

    private suspend fun url(id: String) = store.get(EntityType.TRACK, id)?.let(Track::of)?.url

    @Test
    fun resolvedLinkIsSavedOnTheTrack() = runTest {
        val t = likedFromMediaSession()
        links.onDecided(t.id)
        assertEquals(LINK, url(t.id))
        assertEquals(1, calls)
        assertTrue(links.pending().isEmpty())
    }

    @Test
    fun withoutNetworkTheLikeStaysAndTheLinkComesOnALaterTry() = runTest {
        val t = likedFromMediaSession()
        val research = curation.listResearches().single()
        answer = { LinkLookup.Failed }
        links.onDecided(t.id)
        // a curtida foi mantida, com o URN e sem link
        assertEquals(true, curation.decisionState(t.id, research.id).first)
        assertNull(url(t.id))
        assertEquals(TrackLinks.Pending(1, clock + TrackLinks.BACKOFF_MS[0]), links.pending()[t.id])

        // antes da hora marcada, não pede de novo (sem laço)
        assertEquals(0, links.retryDue())
        assertEquals(1, calls)

        // na hora marcada (abrir o app, sincronização periódica), a rede voltou
        answer = { LinkLookup.Found(LINK) }
        clock += TrackLinks.BACKOFF_MS[0]
        assertEquals(1, links.retryDue())
        assertEquals(LINK, url(t.id))
        assertTrue(links.pending().isEmpty())
    }

    @Test
    fun failuresStopAfterTheLimitWithGrowingWaits() = runTest {
        val t = likedFromMediaSession()
        answer = { LinkLookup.Failed }
        links.onDecided(t.id)
        val waits = mutableListOf<Long>()
        repeat(50) {
            val p = links.pending()[t.id]!!
            if (p.done != null) return@repeat
            waits += p.nextAt - clock
            clock = p.nextAt
            links.retryDue()
        }
        assertEquals(TrackLinks.MAX_ATTEMPTS, calls)
        assertEquals(TrackLinks.DONE_GAVE_UP, links.pending()[t.id]!!.done)
        assertEquals(waits.sorted(), waits) // espera nunca diminui
        clock += 365L * 24 * 60 * 60_000
        links.retryDue()
        assertEquals(TrackLinks.MAX_ATTEMPTS, calls) // desistiu de vez

        // uma nova decisão do usuário dá mais uma rodada
        answer = { LinkLookup.Found(LINK) }
        links.onDecided(t.id)
        assertEquals(LINK, url(t.id))
    }

    @Test
    fun deletedOrPrivateTrackIsNeverTriedAgain() = runTest {
        val t = likedFromMediaSession()
        answer = { LinkLookup.Gone }
        links.onDecided(t.id)
        assertEquals(TrackLinks.DONE_GONE, links.pending()[t.id]!!.done)
        clock += 365L * 24 * 60 * 60_000
        links.retryDue()
        links.onDecided(t.id) // nem uma nova decisão volta a pedir
        assertEquals(1, calls)
        assertNull(url(t.id))
    }

    @Test
    fun existingLinkIsNeverOverwritten() = runTest {
        // faixa que já tem link (ex.: vindo do Chrome): nem entra na fila
        val research = curation.createResearch("Techno")
        val withLink = curation.ensureTrack(TrackInput("A", "B", url = "https://soundcloud.com/b/a-original", urn = "soundcloud:tracks:7"))
        curation.decide(withLink.id, research.id, true)
        assertFalse(links.enqueue(withLink.id))
        links.onDecided(withLink.id)
        assertEquals(0, calls)
        assertEquals("https://soundcloud.com/b/a-original", url(withLink.id))

        // o link chega pela sincronização enquanto a busca acontece: o da sincronização fica
        val t = likedFromMediaSession()
        answer = {
            store.put(EntityType.TRACK, t.id, mapOf("soundcloud_url" to JsonPrimitive("https://soundcloud.com/fixture-artist/from-chrome")))
            LinkLookup.Found(LINK)
        }
        links.onDecided(t.id)
        assertEquals("https://soundcloud.com/fixture-artist/from-chrome", url(t.id))
        assertTrue(links.pending().isEmpty())
    }

    @Test
    fun trackWithoutUrnIsNotQueued() = runTest {
        val t = curation.ensureTrack(TrackInput("Sem id", "Alguém", source = "mediasession"))
        assertFalse(links.enqueue(t.id))
        assertTrue(links.pending().isEmpty())
    }

    private companion object {
        const val LINK = "https://soundcloud.com/fixture-artist/deep-groove"
    }
}
