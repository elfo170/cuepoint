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
 * - A decisão nunca espera pela rede: ela já está salva quando a busca começa, e o lock da fila
 *   nunca fica preso durante o pedido HTTP.
 * - Cada faixa entra numa fila local (`meta` [KEY], fora da sincronização e do backup) **antes**
 *   da primeira tentativa; assim, se o processo morrer ou não houver internet, ela continua lá.
 * - Falha passageira: nova tentativa com espera crescente ([BACKOFF_MS]) ao abrir o app e na
 *   sincronização periódica, até [MAX_ATTEMPTS] tentativas (~2,4 dias de espera somada). Depois
 *   disso a faixa fica marcada ([DONE_GAVE_UP]) e só ganha mais uma rodada se for decidida de novo.
 * - Faixa apagada ou privada (404): fica marcada ([DONE_GONE]) e não é tentada de novo, nem com
 *   uma nova decisão, enquanto a marca durar.
 * - Entradas encerradas saem da fila depois de [DONE_TTL_MS] (30 dias); daí em diante, só uma nova
 *   decisão do usuário faria mais uma busca. Entradas de faixas que já ganharam link, foram
 *   apagadas ou perderam o URN saem na hora. A fila não cresce sem limite.
 * - Nunca sobrescreve um link que já existe (vindo do Chrome, de um compartilhamento etc.), e a
 *   gravação muda **só** `soundcloud_url`: não leva `deleted_at`, então não ressuscita uma faixa
 *   apagada em outro aparelho que ainda não sincronizou.
 */
class TrackLinks(
    private val store: Store,
    private val resolver: TrackLinkResolver = TrackLinkResolver(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable
    data class Pending(val attempts: Int = 0, val nextAt: Long = 0, val done: String? = null, val doneAt: Long? = null)

    private val mutex = Mutex()

    /** Faixas com busca em andamento (protegido por [mutex]); evita duas buscas da mesma faixa. */
    private val inFlight = mutableSetOf<String>()

    /** Faixa decidida: entra na fila (se precisar de link) e tenta resolver na hora. */
    suspend fun onDecided(trackId: String) {
        if (!enqueue(trackId)) return
        retryDue()
    }

    /** Põe a faixa na fila se ela tem URN e não tem link. Retorna se ela está na fila. Não usa a rede. */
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
    suspend fun retryDue(): Int {
        // 1) com o lock: limpa a fila e separa as faixas da vez (sem rede aqui)
        val due = mutex.withLock {
            val state = prune(load())
            save(state)
            val ids = state.filter { (id, p) -> p.done == null && p.nextAt <= now() && id !in inFlight }.keys.toList()
            ids.mapNotNull { id -> needsLink(id)?.urn?.let { id to it } }.also { list -> inFlight += list.map { it.first } }
        }
        var filled = 0
        for ((id, urn) in due) {
            // 2) sem o lock: o pedido HTTP (uma decisão pela notificação não espera por ele)
            val result = try {
                resolver.lookup(urn)
            } catch (e: Throwable) {
                mutex.withLock { inFlight -= id }
                throw e
            }
            // 3) com o lock: aplica o resultado sobre o estado atual
            mutex.withLock {
                inFlight -= id
                val state = load()
                val pending = state[id] ?: Pending(nextAt = now())
                val next = when (result) {
                    is LinkLookup.Found -> {
                        // relê: o link pode ter chegado (sync) enquanto a busca acontecia
                        if (needsLink(id) != null) {
                            // só este campo, como a resolução de conflito: sem o `deleted_at` implícito
                            store.resolve(EntityType.TRACK, id, "soundcloud_url", JsonPrimitive(result.url))
                            filled += 1
                        }
                        null
                    }
                    LinkLookup.Gone -> pending.copy(attempts = pending.attempts + 1, done = DONE_GONE, doneAt = now())
                    LinkLookup.Failed -> {
                        val attempts = pending.attempts + 1
                        if (attempts >= MAX_ATTEMPTS) pending.copy(attempts = attempts, done = DONE_GAVE_UP, doneAt = now())
                        else Pending(attempts, now() + BACKOFF_MS[(attempts - 1).coerceAtMost(BACKOFF_MS.lastIndex)])
                    }
                }
                save(if (next == null) state - id else state + (id to next))
            }
        }
        return filled
    }

    /** Estado da fila (para testes e diagnóstico). */
    suspend fun pending(): Map<String, Pending> = mutex.withLock { load() }

    /** Tira da fila o que não precisa mais dela (faixa resolvida, apagada ou encerrada há muito tempo). */
    private suspend fun prune(state: Map<String, Pending>): Map<String, Pending> =
        state.filter { (id, p) ->
            val expired = p.done != null && now() - (p.doneAt ?: 0) >= DONE_TTL_MS
            !expired && (id in inFlight || needsLink(id) != null)
        }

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

        /**
         * Espera depois da 1ª, 2ª, … falha; da 6ª em diante, 24 h. As 7 esperas entre as 8
         * tentativas somam 1 + 5 + 30 + 120 + 360 + 1440 + 1440 min ≈ 2,4 dias (mais o tempo até a
         * próxima abertura do app ou rodada da sincronização periódica).
         */
        val BACKOFF_MS = listOf(1L, 5, 30, 2 * 60, 6 * 60, 24 * 60).map { it * 60_000 }

        /** Tempo que uma entrada encerrada (gone/gave_up) fica na fila antes de sair: 30 dias. */
        const val DONE_TTL_MS = 30L * 24 * 60 * 60_000
    }
}
