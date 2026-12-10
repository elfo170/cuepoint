package com.elfo170.cuepoint.media

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Resultado da busca do link da faixa a partir do URN (issue #11). */
sealed interface LinkLookup {
    /** Link da faixa (`https://soundcloud.com/<artista>/<faixa>`). */
    data class Found(val url: String) : LinkLookup

    /** O SoundCloud respondeu que a faixa não existe para quem não está logado (apagada ou privada). */
    data object Gone : LinkLookup

    /** Falha passageira (sem internet, tempo esgotado, 429/5xx, página sem o link): tentar de novo depois. */
    data object Failed : LinkLookup
}

/** Resposta HTTP mínima, para os testes injetarem o que quiserem. */
data class HttpText(val status: Int, val body: String)

/**
 * URN → link da faixa **sem credencial**: a página pública do player embutido do SoundCloud
 * (`w.soundcloud.com/player/?url=https://api.soundcloud.com/tracks/<id>`) traz o link da faixa em
 * `<link rel="canonical">`. Não usa a API (que exige `client_id`/OAuth e Artist Pro), nem chave
 * nenhuma; é o mesmo tipo de leitura de página pública que o [UrnResolver] já faz no sentido
 * inverso (link → URN). Faixa apagada ou privada responde 404.
 */
open class TrackLinkResolver(private val fetch: suspend (String) -> HttpText = ::httpGet) {
    open suspend fun lookup(urn: String): LinkLookup {
        val id = URN.matchEntire(urn)?.groupValues?.get(1) ?: return LinkLookup.Gone
        val res = runCatching { fetch(widgetUrl(id)) }.getOrNull() ?: return LinkLookup.Failed
        return when (res.status) {
            in 200..299 -> canonical(res.body)?.let(LinkLookup::Found) ?: LinkLookup.Failed
            404, 410 -> LinkLookup.Gone
            else -> LinkLookup.Failed
        }
    }

    companion object {
        private val URN = Regex("""^soundcloud:tracks:(\d+)$""")
        private val CANONICAL = Regex("""<link[^>]+rel="canonical"[^>]*>""")
        private val HREF = Regex("""href="([^"]+)"""")

        fun widgetUrl(id: String): String =
            "https://w.soundcloud.com/player/?url=" + URLEncoder.encode("https://api.soundcloud.com/tracks/$id", "UTF-8")

        /** Link canônico da página, só se for link de faixa (dois segmentos, sem rotas reservadas). */
        fun canonical(html: String): String? =
            CANONICAL.find(html)?.value?.let { HREF.find(it)?.groupValues?.get(1) }
                ?.replace("&amp;", "&")
                ?.let(SoundCloudUrls::normalizeTrackUrl)

        suspend fun httpGet(url: String): HttpText = withContext(Dispatchers.IO) {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) CuePoint")
            try {
                val status = conn.responseCode
                val body = if (status in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else ""
                HttpText(status, body)
            } finally {
                conn.disconnect()
            }
        }
    }
}
