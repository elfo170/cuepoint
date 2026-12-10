package com.elfo170.cuepoint.media

import com.elfo170.cuepoint.core.EntityType
import com.elfo170.cuepoint.core.Merge
import com.elfo170.cuepoint.data.Store
import com.elfo170.cuepoint.data.Track
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive

/**
 * Grava o link (`soundcloud_url`) das faixas curtidas que só têm o URN (issue #11: a sessão de
 * mídia do app do SoundCloud entrega o número da faixa, não o link).
 *
 * - A decisão nunca espera pela rede: ela já está salva quando a busca começa.
 * - Cada faixa entra numa fila local (`meta` [KEY], fora da sincronização e do backup) **antes**
 *   da primeira tentativa; assim, se o processo morrer ou não houver internet, ela continua lá.
 * - Falha passageira: nova tentativa com espera crescente ([BACKOFF_MS]) ao abrir o app e na
 *   sincronização periódica, até [MAX_ATTEMPTS] tentativas. Depois disso a faixa fica marcada
 *   ([DONE_GAVE_UP]) e só ganha mais uma rodada se for decidida de novo (nova ação do usuário).
 * - Faixa apagada ou privada (404): fica marcada ([DONE_GONE]) e nunca é tentada de novo. Um URN
 *   apagado não volta a existir, e uma faixa privada não tem link público que sirva a quem lê o
 *   backup.
 * - Nunca sobrescreve um link que já existe (vindo do Chrome, de um compartilhamento etc.).
 */
class TrackLinks(
    private val store: Store,
    private val resolver: TrackLinkResolver = TrackLinkResolver(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    data class Pending(val attempts: Int = 0, val nextAt: Long = 0, val done: String? = null)

    private val mutex = Mutex()

    /** Faixa decidida: entra na fila (se precisar de link) e tenta resolver na hora. */
    suspend fun onDecided(trackId: String) {
        if (!enqueue(trackId)) return
        retryDue()
    }

    /** Põe a faixa na fila se ela tem URN e não tem link. Retorna se ela está na fila. */
    suspend fun enqueue(trackId: String): Boolean = mutex.withLock {
        val track = needsLink(trackId) ?: return@withLock false
        val state = load()
        val current = state[track.id]
        when {
            current?.done == DONE_GONE -> return@withLock false
            current == null || current.done == DONE_GAVE_UP -> save(state + (track.id to Pending(nextAt = now())))
        }
        true
    }

    /** Tenta as faixas da fila cuja vez chegou. Retorna quantos links foram gravados. */
    suspend fun retryDue(): Int = mutex.withLock {
        var state = load()
        var filled = 0
        for ((id, pending) in state) {
            if (pending.done != null || pending.nextAt > now()) continue
            val track = needsLink(id)
            if (track == null) {
                state = state - id // já tem link, foi apagada ou perdeu o URN: nada a fazer
                continue
            }
            state = when (val r = resolver.lookup(track.urn!!)) {
                is LinkLookup.Found -> {
                    // relê: o link pode ter chegado (sync) enquanto a busca acontecia
                    if (needsLink(id) != null) {
                        store.put(EntityType.TRACK, id, mapOf("soundcloud_url" to JsonPrimitive(r.url)))
                        filled += 1
                    }
                    state - id
                }
                LinkLookup.Gone -> state + (id to pending.copy(attempts = pending.attempts + 1, done = DONE_GONE))
                LinkLookup.Failed -> {
                    val attempts = pending.attempts + 1
                    if (attempts >= MAX_ATTEMPTS) state + (id to pending.copy(attempts = attempts, done = DONE_GAVE_UP))
                    else state + (id to Pending(attempts, now() + BACKOFF_MS[(attempts - 1).coerceAtMost(BACKOFF_MS.lastIndex)]))
                }
            }
        }
        save(state)
        filled
    }

    /** Estado da fila (para testes e diagnóstico). */
    suspend fun pending(): Map<String, Pending> = mutex.withLock { load() }

    private suspend fun needsLink(id: String): Track? =
        store.get(EntityType.TRACK, id)?.let(Track::of)
            ?.takeIf { !it.deleted && it.mergedInto == null && it.urn != null && it.url == null }

    private suspend fun load(): Map<String, Pending> =
        store.getMeta(KEY)?.let { runCatching { Merge.json.decodeFromString<Map<String, Pending>>(it) }.getOrNull() } ?: emptyMap()

    private suspend fun save(state: Map<String, Pending>) {
        if (state.isEmpty()) store.deleteMeta(KEY) else store.setMeta(KEY, Merge.json.encodeToString(state))
    }

    companion object {
        const val KEY = "links.pending"
        const val DONE_GONE = "gone"
        const val DONE_GAVE_UP = "gave_up"

        /** Tentativas no total (a primeira é na hora da decisão). */
        const val MAX_ATTEMPTS = 8

        /** Espera depois da 1ª, 2ª, … falha; da 6ª em diante, 24 h. Oito tentativas cobrem ~4 dias. */
        val BACKOFF_MS = listOf(1L, 5, 30, 2 * 60, 6 * 60, 24 * 60).map { it * 60_000 }
    }
}
