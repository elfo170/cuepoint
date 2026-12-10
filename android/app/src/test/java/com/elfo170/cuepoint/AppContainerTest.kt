package com.elfo170.cuepoint

import android.Manifest
import androidx.test.core.app.ApplicationProvider
import com.elfo170.cuepoint.data.TrackInput
import com.elfo170.cuepoint.media.CurationNotification
import com.elfo170.cuepoint.core.EntityType
import com.elfo170.cuepoint.core.Ids
import com.elfo170.cuepoint.data.Track
import com.elfo170.cuepoint.media.HttpText
import com.elfo170.cuepoint.media.TrackLinkResolver
import com.elfo170.cuepoint.media.UrnResolver
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AppContainerTest {
    private companion object {
        const val WIDGET_PAGE = """<html><head><link rel="canonical" href="https://soundcloud.com/fixture-artist/deep-groove"></head><body></body></html>"""
    }

    private val page = """<meta property="twitter:app:url:googleplay" content="soundcloud://sounds:555"><meta property="og:title" content="Título Real">"""

    private val opened = mutableListOf<AppContainer>()

    /**
     * Fechar o Room enquanto ele ainda abre o banco (consultas do `init` do container) trava os dois
     * lados (lock do Room x lock de abertura). Uma consulta antes de fechar garante o banco aberto.
     */
    @org.junit.After
    fun tearDown() = opened.forEach { app ->
        runBlocking { app.store.getMeta("test.ready") }
        app.close()
    }

    /** Resposta da página do player embutido (link da faixa); `null` = sem internet. */
    @Volatile private var widget: HttpText? = HttpText(200, WIDGET_PAGE)
    private var clock = 1_000_000L
    @Volatile private var lookups = 0
    @Volatile private var failWith: Exception? = null

    // nenhum teste toca a rede: a página do player é falsa
    private fun container() = AppContainer(
        ApplicationProvider.getApplicationContext(), inMemory = true, resolver = UrnResolver { page },
        linkResolver = object : TrackLinkResolver({ lookups++; widget ?: throw java.io.IOException("offline") }) {
            override suspend fun lookup(urn: String): com.elfo170.cuepoint.media.LinkLookup {
                failWith?.let { lookups++; throw it }
                return super.lookup(urn)
            }
        },
        clock = { clock },
        linkSpacing = {},
    ).also { opened += it }

    private suspend fun storedUrl(app: AppContainer, urn: String) =
        app.store.get(EntityType.TRACK, Ids.trackIdFromUrn(urn))?.let(Track::of)?.url

    private suspend fun awaitUrl(app: AppContainer, urn: String): String? {
        withTimeout(5000) { while (storedUrl(app, urn) == null) delay(20) }
        return storedUrl(app, urn)
    }

    // ------------------------------------------------- issue #11: link da faixa curtida no celular

    @Test
    fun likeFromMediaSessionSavesTheTrackLink() = runBlocking {
        val app = container()
        val research = app.curation.createResearch("Latin Bass")
        app.curation.setActiveResearchId(research.id)
        app.setNowPlaying(TrackInput("Deep Groove", "Fixture Artist", urn = "soundcloud:tracks:321", source = AppContainer.MEDIA_SESSION_SOURCE))
        app.decideCurrent(true)
        assertEquals(true, app.currentState.value?.decision)
        assertEquals("https://soundcloud.com/fixture-artist/deep-groove", awaitUrl(app, "soundcloud:tracks:321"))
    }

    @Test
    fun clearingTheDecisionDoesNotLookForTheLink() = runBlocking {
        val app = container()
        val research = app.curation.createResearch("Latin Bass")
        app.curation.setActiveResearchId(research.id)
        app.setNowPlaying(TrackInput("Deep Groove", "Fixture Artist", urn = "soundcloud:tracks:321", source = AppContainer.MEDIA_SESSION_SOURCE))
        app.decideCurrent(null)
        delay(300)
        assertEquals(0, lookups)
        assertNull(storedUrl(app, "soundcloud:tracks:321"))
    }

    @Test
    fun likeWithoutInternetIsKeptAndTheButtonFetchesTheLinkLater() = runBlocking {
        val app = container()
        val research = app.curation.createResearch("Latin Bass")
        app.curation.setActiveResearchId(research.id)
        widget = null // sem internet
        app.setNowPlaying(TrackInput("Deep Groove", "Fixture Artist", urn = "soundcloud:tracks:321", source = AppContainer.MEDIA_SESSION_SOURCE))
        app.decideCurrent(true)
        val id = Ids.trackIdFromUrn("soundcloud:tracks:321")
        withTimeout(5000) { while (lookups < 1) delay(20) }
        delay(200)
        assertEquals(true, app.curation.decisionState(id, research.id).first)
        assertNull(storedUrl(app, "soundcloud:tracks:321"))

        // a internet voltou; o toque em "Buscar links" grava o link e mostra o resultado
        widget = HttpText(200, WIDGET_PAGE)
        app.fetchMissingLinks()
        val done = withTimeout(5000) { app.linkFetch.filter { it?.running == false }.first() }!!
        assertEquals(1, done.found)
        assertEquals("https://soundcloud.com/fixture-artist/deep-groove", storedUrl(app, "soundcloud:tracks:321"))
    }

    @Test
    fun buttonComesBackAfterAnErrorAndShowsTheFailure() = runBlocking {
        val app = container()
        val research = app.curation.createResearch("Latin Bass")
        for (n in 1..2) {
            val t = app.curation.ensureTrack(TrackInput("Faixa $n", "Fixture Artist", urn = "soundcloud:tracks:$n", source = AppContainer.MEDIA_SESSION_SOURCE))
            app.curation.decide(t.id, research.id, true)
        }
        withTimeout(5000) { app.linkStatus.filter { it.pending == 2 }.first() }
        failWith = IllegalStateException("resolver quebrado")
        app.fetchMissingLinks()
        val done = withTimeout(5000) { app.linkFetch.filter { it?.running == false }.first() }!!
        assertEquals(2, done.failed)
        assertEquals(0, done.found)
        // o botão volta a funcionar: um novo toque roda de novo e agora acha os links
        failWith = null
        app.fetchMissingLinks()
        val again = withTimeout(5000) { app.linkFetch.filter { it?.running == false && it.found == 2 }.first() }!!
        assertEquals(0, again.failed)
    }

    @Test
    fun cardCountsOnlyWhatTheButtonWillTryAndShowsDeletedOrPrivateApart() = runBlocking {
        val app = container()
        val research = app.curation.createResearch("Latin Bass")
        for (n in 1..3) {
            val t = app.curation.ensureTrack(TrackInput("Faixa $n", "Fixture Artist", urn = "soundcloud:tracks:$n", source = AppContainer.MEDIA_SESSION_SOURCE))
            app.curation.decide(t.id, research.id, true)
        }
        withTimeout(5000) { app.linkStatus.filter { it == AppContainer.LinkStatus(pending = 3, gone = 0) }.first() }
        widget = HttpText(404, "") // apagadas ou privadas
        app.links.onDecided(Ids.trackIdFromUrn("soundcloud:tracks:1"))
        val status = withTimeout(5000) { app.linkStatus.filter { it == AppContainer.LinkStatus(pending = 2, gone = 1) }.first() }
        assertEquals(AppContainer.LinkStatus(pending = 2, gone = 1), status)
    }

    @Test
    fun nothingIsSentToSoundCloudWithoutAUserAction() = runBlocking {
        val app = container()
        // faixa sem link já na biblioteca (curtida antes, sem internet)
        val research = app.curation.createResearch("Latin Bass")
        val t = app.curation.ensureTrack(TrackInput("Deep Groove", "Fixture Artist", urn = "soundcloud:tracks:321", source = AppContainer.MEDIA_SESSION_SOURCE))
        app.curation.decide(t.id, research.id, true)
        // abrir o app (o que o CuePointApp faz) e a sincronização periódica (o que o SyncWorker faz)
        app.startBackgroundSync()
        app.sync.syncAll()
        // tocar a faixa e escrever no banco também não buscam
        app.setNowPlaying(TrackInput("Deep Groove", "Fixture Artist", urn = "soundcloud:tracks:321", source = AppContainer.MEDIA_SESSION_SOURCE))
        app.curation.createResearch("Outra")
        delay(4000) // passa o agrupamento de 3 s da sincronização por alteração
        assertEquals(0, lookups)
        assertNull(storedUrl(app, "soundcloud:tracks:321"))
    }

    @Test
    fun notificationActionDecidesCurrentTrackInActiveResearch() = runBlocking {
        val app = container()
        val research = app.curation.createResearch("Latin Bass")
        app.curation.setActiveResearchId(research.id)
        app.setNowPlaying(TrackInput("Deep Groove", "Fixture Artist", urn = "soundcloud:tracks:1"))
        app.decideCurrent(true)
        assertEquals(true, app.currentState.value?.decision)
        app.decideCurrent(false)
        assertEquals(false, app.currentState.value?.decision)
        app.decideCurrent(null)
        assertEquals(null, app.currentState.value?.decision)
    }

    @Test
    fun sharedUrlIsResolvedToUrnAndRealMetadata() = runBlocking {
        val app = container()
        app.setNowPlaying(TrackInput("slug", "dj", url = "https://soundcloud.com/dj/slug", source = "share"))
        val resolved = withTimeout(5000) { app.nowPlaying.filter { it?.urn != null }.first() }!!
        assertEquals("soundcloud:tracks:555", resolved.urn)
        assertEquals("Título Real", resolved.title)
    }

    // ------------------------------------------------- issue #1: notificação dispensada

    private fun notificationShown(): Boolean {
        val manager = ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSystemService(android.app.NotificationManager::class.java)
        return Shadows.shadowOf(manager).getNotification(CurationNotification.NOTIFICATION_ID) != null
    }

    /** A notificação é atualizada em segundo plano: espera o estado esperado (ou falha). */
    private suspend fun awaitShown(expected: Boolean) {
        withTimeout(5000) { while (notificationShown() != expected) delay(20) }
        delay(200) // dá tempo a atualizações atrasadas de mudarem o resultado
        assertEquals(expected, notificationShown())
    }

    private suspend fun playingContainer(): AppContainer {
        Shadows.shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>())
            .grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val app = container()
        val research = app.curation.createResearch("Latin Bass")
        app.curation.setActiveResearchId(research.id)
        app.setNowPlaying(TrackInput("Deep Groove", "Fixture Artist", urn = "soundcloud:tracks:1", source = AppContainer.MEDIA_SESSION_SOURCE))
        awaitShown(true)
        return app
    }

    @Test
    fun dismissedNotificationIsNotRepublishedUntilAppOpens() = runBlocking {
        val app = playingContainer()
        app.setNotificationDismissed(true)
        awaitShown(false)
        assertEquals("1", app.store.getMeta(AppContainer.KEY_NOTIF_DISMISSED))

        // reconexão do serviço de leitura, nova faixa e escrita no banco não a recriam
        app.refreshNotification()
        app.setNowPlaying(TrackInput("Next One", "Other", urn = "soundcloud:tracks:2", source = AppContainer.MEDIA_SESSION_SOURCE))
        app.curation.createResearch("Outra")
        awaitShown(false)

        // abrir o app reativa
        app.setNotificationDismissed(false)
        awaitShown(true)
        assertNull(app.store.getMeta(AppContainer.KEY_NOTIF_DISMISSED))
    }

    @Test
    fun endedSessionClearsMediaTrackButKeepsSharedTrack() = runBlocking {
        val app = playingContainer()
        app.clearMediaSessionTrack()
        assertNull(app.nowPlaying.value)
        awaitShown(false)

        val shared = TrackInput("Shared", "dj", urn = "soundcloud:tracks:9", source = "share")
        app.setNowPlaying(shared)
        app.clearMediaSessionTrack()
        assertEquals(shared, app.nowPlaying.value)
    }
}
