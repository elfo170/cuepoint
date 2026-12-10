package com.elfo170.cuepoint.media

import com.elfo170.cuepoint.core.EntityType
import com.elfo170.cuepoint.core.Merge
import com.elfo170.cuepoint.data.Store
import com.elfo170.cuepoint.data.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive

/**
 * Grava o link (`soundcloud_url`) das faixas que só têm o URN (issue #11: a sessão de mídia do app
 * do SoundCloud entrega o número da faixa, não o link).
 *
 * **Só por ação do usuário** (decisão do dono do projeto): a busca acontece como consequência
 * direta de um toque, nunca em segundo plano.
 * - [onDecided]: o usuário decidiu a faixa (✓/✗ pela notificação ou pela Curadoria).
 * - [fetchMissing]: o botão "Buscar links" (Músicas), que tenta as faixas sem link, no máximo
 *   [BATCH] por toque, com [SPACING_MS] entre um pedido e outro.
 * - Falhou (sem internet, 429, 5xx, página sem o link): a decisão já está salva e a faixa fica sem
 *   link. A próxima tentativa é no próximo toque. Não há timer, nem nova tentativa sozinha.
 * - Faixa apagada ou privada (404/410): ganha a marca "gone" ([KEY], `meta` local, fora da
 *   sincronização e do backup). O botão pula essas faixas; uma nova decisão daquela faixa tenta de
 *   novo (é um toque do usuário nela). As marcas de faixas que ganharam link, foram apagadas ou
 *   perderam o URN saem da lista a cada uso do botão.
 * - Nunca sobrescreve um link que já existe. A gravação muda **só** `soundcloud_url` (operação
 *   `resolve`), sem o `deleted_at` implícito: não ressuscita uma faixa apagada em outro aparelho.
 * - O lock nunca fica preso durante o pedido HTTP; uma faixa em busca não é buscada duas vezes.
 */
class TrackLinks(
    private val store: Store,
    private val resolver: TrackLinkResolver = TrackLinkResolver(),
    private val now: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    /** Andamento e resultado de um toque em "Buscar links". */
    data class FetchProgress(
        val running: Boolean,
        val done: Int,
        val total: Int,
        val found: Int = 0,
        val gone: Int = 0,
        val failed: Int = 0,
        /** Faixas que ainda ficam sem link e podem ser buscadas num próximo toque. */
        val remaining: Int = 0,
    )

    private val mutex = Mutex()
    private val fetchMutex = Mutex()

    /** Faixas com busca em andamento (protegido por [mutex]). */
    private val inFlight = mutableSetOf<String>()

    /** O usuário decidiu a faixa: busca o link agora, se ela tiver URN e não tiver link. */
    suspend fun onDecided(trackId: String): LinkLookup? {
        val urn = mutex.withLock { needsLink(trackId)?.urn?.takeIf { inFlight.add(trackId) } } ?: return null
        return lookupAndApply(trackId, urn)
    }

    /** Faixas com URN e sem link que o botão tentaria (sem as marcadas como apagadas/privadas). */
    suspend fun missing(): List<Track> {
        val gone = mutex.withLock { load() }
        return store.all(EntityType.TRACK).map(Track::of).filter { linkless(it) && it.id !in gone }
    }

    /**
     * Botão "Buscar links": tenta até [limit] faixas sem link, uma por vez e espaçadas. Só um toque
     * roda por vez (um segundo toque durante a busca devolve `null`).
     */
    suspend fun fetchMissing(limit: Int = BATCH, onProgress: (FetchProgress) -> Unit = {}): FetchProgress? {
        if (!fetchMutex.tryLock()) return null
        // começa "rodando" antes de qualquer trabalho: o `finally` sempre devolve running = false
        var p = FetchProgress(running = true, done = 0, total = 0)
        try {
            onProgress(p)
            mutex.withLock { save(load().filterKeys { needsLink(it) != null }) } // limpa marcas antigas
            val batch = missing().take(limit)
            p = p.copy(total = batch.size)
            onProgress(p)
            for ((i, track) in batch.withIndex()) {
                if (i > 0) sleep(SPACING_MS)
                val claimed = mutex.withLock { needsLink(track.id) != null && inFlight.add(track.id) }
                val r = if (!claimed) null else try {
                    lookupAndApply(track.id, track.urn!!)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LinkLookup.Failed // erro inesperado numa faixa: conta como falha e segue
                }
                p = p.copy(
                    done = i + 1,
                    found = p.found + if (r is LinkLookup.Found) 1 else 0,
                    gone = p.gone + if (r == LinkLookup.Gone) 1 else 0,
                    failed = p.failed + if (r == LinkLookup.Failed) 1 else 0,
                )
                onProgress(p)
            }
            p = p.copy(running = false, remaining = missing().size)
            return p
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // erro fora de uma faixa (ex.: banco): o que não foi feito conta como falha
            p = p.copy(running = false, failed = p.failed + (p.total - p.done).coerceAtLeast(0), done = p.total)
            return p
        } finally {
            if (p.running) p = p.copy(running = false) // cancelado: o botão também volta
            onProgress(p)
            fetchMutex.unlock()
        }
    }

    /** Marcas de faixa apagada/privada (para testes e diagnóstico): id da faixa → quando. */
    suspend fun goneMarks(): Map<String, Long> = mutex.withLock { load() }

    /** Pedido HTTP sem o lock; o resultado é aplicado com o lock. Exige a faixa em [inFlight]. */
    private suspend fun lookupAndApply(id: String, urn: String): LinkLookup {
        val result = try {
            resolver.lookup(urn)
        } catch (e: Throwable) {
            mutex.withLock { inFlight -= id }
            throw e
        }
        mutex.withLock {
            inFlight -= id
            val marks = load()
            when (result) {
                is LinkLookup.Found -> {
                    // relê: o link pode ter chegado (sincronização) enquanto a busca acontecia
                    if (needsLink(id) != null) {
                        // só este campo, como a resolução de conflito: sem o `deleted_at` implícito
                        store.resolve(EntityType.TRACK, id, "soundcloud_url", JsonPrimitive(result.url))
                    }
                    if (id in marks) save(marks - id)
                }
                LinkLookup.Gone -> save(marks + (id to now()))
                LinkLookup.Failed -> Unit // fica sem link; a próxima tentativa é no próximo toque
            }
        }
        return result
    }

    private fun linkless(t: Track) = !t.deleted && t.mergedInto == null && t.urn != null && t.url == null

    private suspend fun needsLink(id: String): Track? = store.get(EntityType.TRACK, id)?.let(Track::of)?.takeIf(::linkless)

    private suspend fun load(): Map<String, Long> = parseMarks(store.getMeta(KEY))

    private suspend fun save(marks: Map<String, Long>) {
        if (marks.isEmpty()) store.deleteMeta(KEY) else store.setMeta(KEY, Merge.json.encodeToString(marks))
    }

    companion object {
        /** Faixas marcadas como apagadas/privadas (404/410). */
        const val KEY = "links.gone"

        /** Máximo de faixas por toque em "Buscar links". */
        const val BATCH = 25

        /** Intervalo entre dois pedidos do mesmo toque. */
        const val SPACING_MS = 1_000L

        /** Marcas gravadas em [KEY] (id da faixa → quando); vazio se não houver ou não der para ler. */
        fun parseMarks(json: String?): Map<String, Long> =
            json?.let { runCatching { Merge.json.decodeFromString<Map<String, Long>>(it) }.getOrNull() } ?: emptyMap()
    }
}
