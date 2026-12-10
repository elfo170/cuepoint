package com.elfo170.cuepoint.media

import androidx.test.core.app.ApplicationProvider
import com.elfo170.cuepoint.core.EntityType
import com.elfo170.cuepoint.core.Merge
import com.elfo170.cuepoint.core.Op
import com.elfo170.cuepoint.core.Replica
import com.elfo170.cuepoint.data.Conflicts
import com.elfo170.cuepoint.data.CuePointDatabase
import com.elfo170.cuepoint.data.Curation
import com.elfo170.cuepoint.data.Store
import com.elfo170.cuepoint.data.Track
import com.elfo170.cuepoint.data.TrackInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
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

/** Link das faixas que só têm o URN (issue #11), buscado só por toque do usuário. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TrackLinksTest {
    private lateinit var db: CuePointDatabase
    private lateinit var store: Store
    private lateinit var curation: Curation
    @Volatile private var calls = 0
    @Volatile private var answer: suspend (String) -> LinkLookup = { urn -> LinkLookup.Found(linkOf(urn)) }
    private val sleeps = mutableListOf<Long>()
    private lateinit var links: TrackLinks

    @Before
    fun setUp() {
        db = CuePointDatabase.create(ApplicationProvider.getApplicationContext(), inMemory = true)
        store = Store(db)
        curation = Curation(store)
        val resolver = object : TrackLinkResolver() {
            override suspend fun lookup(urn: String): LinkLookup { calls++; return answer(urn) }
        }
        links = TrackLinks(store, resolver, now = { 1_000_000L }, sleep = { sleeps += it })
    }

    @After
    fun tearDown() = db.close()

    private fun linkOf(urn: String) = "https://soundcloud.com/fixture-artist/faixa-${urn.substringAfterLast(':')}"

    /** Como a sessão de mídia do SoundCloud entrega: título, artista e URN, sem link; já curtida. */
    private suspend fun liked(n: Int = 123): Track {
        val research = curation.listResearches().firstOrNull() ?: curation.createResearch("Latin Bass")
        val t = curation.ensureTrack(TrackInput("Faixa $n", "Fixture Artist", urn = "soundcloud:tracks:$n", source = "mediasession"))
        curation.decide(t.id, research.id, true)
        assertNull(t.url)
        return t
    }

    private suspend fun url(id: String) = store.get(EntityType.TRACK, id)?.let(Track::of)?.url

    @Test
    fun decisionClickResolvesAndSavesTheLink() = runTest {
        val t = liked()
        assertEquals(LinkLookup.Found(linkOf("soundcloud:tracks:123")), links.onDecided(t.id))
        assertEquals(linkOf("soundcloud:tracks:123"), url(t.id))
        assertEquals(1, calls)
    }

    @Test
    fun failureKeepsTheDecisionAndWaitsForTheNextClick() = runTest {
        val t = liked()
        val research = curation.listResearches().single()
        answer = { LinkLookup.Failed } // sem internet
        assertEquals(LinkLookup.Failed, links.onDecided(t.id))
        assertEquals(true, curation.decisionState(t.id, research.id).first)
        assertNull(url(t.id))
        assertEquals(listOf(t.id), links.missing().map { it.id }) // continua "sem link"
        assertEquals(1, calls) // e nada tenta de novo sozinho

        // próximo toque: o botão "Buscar links"
        answer = { urn -> LinkLookup.Found(linkOf(urn)) }
        val r = links.fetchMissing()!!
        assertEquals(1, r.found)
        assertEquals(linkOf("soundcloud:tracks:123"), url(t.id))
        assertTrue(links.missing().isEmpty())
    }

    @Test
    fun buttonRespectsTheLimitSpacesRequestsAndReportsProgress() = runTest {
        repeat(30) { liked(it + 1) }
        val seen = mutableListOf<TrackLinks.FetchProgress>()
        val r = links.fetchMissing(onProgress = { seen += it })!!
        assertEquals(TrackLinks.BATCH, calls)
        assertEquals(TrackLinks.FetchProgress(running = false, done = 25, total = 25, found = 25, remaining = 5), r)
        assertEquals(List(TrackLinks.BATCH - 1) { TrackLinks.SPACING_MS }, sleeps) // espaçados, sem esperar antes do 1º
        assertEquals(TrackLinks.FetchProgress(running = true, done = 0, total = 0), seen.first()) // "Buscando…" na hora
        assertEquals((0..25).toList(), seen.filter { it.running && it.total > 0 }.map { it.done })
        assertEquals(r, seen.last())
        // segundo toque: as 5 que faltaram
        assertEquals(5, links.fetchMissing()!!.found)
        assertEquals(30, calls)
        assertEquals(TrackLinks.FetchProgress(running = false, done = 0, total = 0), links.fetchMissing())
    }

    @Test
    fun unexpectedErrorCountsAsFailureAndTheButtonStopsRunning() = runTest {
        repeat(3) { liked(it + 1) }
        val seen = mutableListOf<TrackLinks.FetchProgress>()
        // a 2ª faixa explode no meio da busca (erro inesperado, não um Failed)
        answer = { urn -> if (urn.endsWith(":2")) error("falha inesperada") else LinkLookup.Found(linkOf(urn)) }
        val r = links.fetchMissing(onProgress = { seen += it })!!
        assertFalse(r.running)
        assertEquals(2, r.found)
        assertEquals(1, r.failed)
        assertEquals(1, r.remaining)
        assertFalse(seen.last().running)
        // nada ficou preso: a faixa que falhou pode ser buscada no próximo toque
        answer = { urn -> LinkLookup.Found(linkOf(urn)) }
        assertEquals(1, links.fetchMissing()!!.found)
    }

    @Test
    fun deletedOrPrivateTrackIsMarkedSkippedByTheButtonAndRetriedOnlyByANewDecision() = runTest {
        val t = liked()
        answer = { LinkLookup.Gone }
        val r = links.fetchMissing()!!
        assertEquals(1, r.gone)
        assertEquals(setOf(t.id), links.goneMarks().keys)
        // o botão pula a faixa marcada
        assertEquals(TrackLinks.FetchProgress(running = false, done = 0, total = 0), links.fetchMissing())
        assertEquals(1, calls)
        // decidir a faixa de novo é um toque nela: tenta, e se achar, tira a marca
        answer = { urn -> LinkLookup.Found(linkOf(urn)) }
        links.onDecided(t.id)
        assertEquals(linkOf("soundcloud:tracks:123"), url(t.id))
        assertTrue(links.goneMarks().isEmpty())
    }

    @Test
    fun marksOfTracksThatNoLongerNeedALinkAreCleanedUp() = runTest {
        val t = liked()
        answer = { LinkLookup.Gone }
        links.onDecided(t.id)
        // o link chegou pela sincronização (ex.: do Chrome)
        store.put(EntityType.TRACK, t.id, mapOf("soundcloud_url" to JsonPrimitive("https://soundcloud.com/fixture-artist/do-chrome")))
        links.fetchMissing()
        assertTrue(links.goneMarks().isEmpty())
    }

    @Test
    fun existingLinkIsNeverOverwritten() = runTest {
        val research = curation.createResearch("Techno")
        val withLink = curation.ensureTrack(TrackInput("A", "B", url = "https://soundcloud.com/b/a-original", urn = "soundcloud:tracks:7"))
        curation.decide(withLink.id, research.id, true)
        assertNull(links.onDecided(withLink.id))
        links.fetchMissing()
        assertEquals(0, calls)
        assertEquals("https://soundcloud.com/b/a-original", url(withLink.id))

        // o link chega pela sincronização enquanto a busca acontece: o da sincronização fica
        val t = liked()
        answer = { urn ->
            store.put(EntityType.TRACK, t.id, mapOf("soundcloud_url" to JsonPrimitive("https://soundcloud.com/fixture-artist/from-chrome")))
            LinkLookup.Found(linkOf(urn))
        }
        links.onDecided(t.id)
        assertEquals("https://soundcloud.com/fixture-artist/from-chrome", url(t.id))
    }

    @Test
    fun trackWithoutUrnIsNeverLookedUp() = runTest {
        val t = curation.ensureTrack(TrackInput("Sem id", "Alguém", source = "mediasession"))
        assertNull(links.onDecided(t.id))
        assertTrue(links.missing().isEmpty())
        assertEquals(0, calls)
    }

    @Test
    fun theLinkWriteChangesOnlyTheLinkField() = runTest {
        val t = liked()
        links.onDecided(t.id)
        val op: Op = Merge.json.decodeFromString(db.dao().events().last().json)
        assertEquals(t.id, op.entityId)
        assertEquals(setOf("soundcloud_url"), op.fields.keys) // sem deleted_at implícito
    }

    @Test
    fun trackDeletedOnThePcBeforeSyncStaysDeleted() = runTest {
        // PC = réplica; a faixa curtida no celular chega a ele
        val pc = Replica("bbbbbbbb-0000-4000-8000-00000000000b", store.init().userId)
        val t = liked()
        answer = { LinkLookup.Failed } // sem rede na hora da curtida
        links.onDecided(t.id)
        pc.receive(store.opsSince(pc.vv))

        // o PC apaga a faixa; o celular ainda não sabe, e o usuário toca em "Buscar links"
        pc.delete(EntityType.TRACK, t.id)
        answer = { urn -> LinkLookup.Found(linkOf(urn)) }
        assertEquals(1, links.fetchMissing()!!.found)

        // sincronizam nos dois sentidos
        store.receive(pc.opsSince(store.versionVector()))
        pc.receive(store.opsSince(pc.vv))

        assertFalse(Merge.isAlive(store.get(EntityType.TRACK, t.id)))
        assertFalse(Merge.isAlive(pc.get(EntityType.TRACK, t.id)))
        assertTrue(Conflicts.load(store).isEmpty())
        assertTrue(pc.conflicts().isEmpty())
    }

    @Test
    fun theLockIsFreeWhileWaitingForTheNetwork() = runBlocking {
        val first = liked(1)
        val gate = CompletableDeferred<LinkLookup>()
        answer = { gate.await() }
        val running = launch(Dispatchers.Default) { links.onDecided(first.id) }
        withTimeout(5_000) { while (calls < 1) delay(10) } // a busca está esperando a rede

        // outra decisão resolve na hora, sem esperar a primeira
        val other = liked(2)
        answer = { urn -> LinkLookup.Found(linkOf(urn)) }
        withTimeout(5_000) { links.onDecided(other.id) }
        assertEquals(linkOf("soundcloud:tracks:2"), url(other.id))
        // e a faixa que já está em busca não é buscada de novo
        assertNull(links.onDecided(first.id))
        assertEquals(2, calls)

        gate.complete(LinkLookup.Found(linkOf("soundcloud:tracks:1")))
        running.join()
        assertEquals(linkOf("soundcloud:tracks:1"), url(first.id))
    }
}
