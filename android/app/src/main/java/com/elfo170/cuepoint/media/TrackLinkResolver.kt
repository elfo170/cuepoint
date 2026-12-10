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
        private val HEAD = Regex("""<head\b[^>]*>(.*?)</head\s*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val COMMENT = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
        private val SCRIPT = Regex("""<(script|style|noscript|template)\b.*?</\1\s*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val LINK_TAG = Regex("""<link\b([^>]*)>""", RegexOption.IGNORE_CASE)

        /** Atributo próprio da tag (`rel=`, não `data-rel=`), com aspas duplas ou simples. */
        private fun attr(attrs: String, name: String): String? =
            Regex("""(?:^|\s)${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE).find(attrs)
                ?.groupValues?.let { it[1].ifEmpty { it[2] } }

        /** Segmento de permalink do SoundCloud: letras, números, `_` e `-` (recusa `.`, `..`, `%2e` etc.). */
        private val SEGMENT = Regex("""^[A-Za-z0-9_-]+$""")

        fun widgetUrl(id: String): String =
            "https://w.soundcloud.com/player/?url=" + URLEncoder.encode("https://api.soundcloud.com/tracks/$id", "UTF-8")

        /**
         * Link canônico da página: só a tag `<link rel="canonical">` de verdade, dentro do `<head>`,
         * fora de comentários e de `<script>`. Vale só link de faixa (`usuário/faixa`, sem rotas
         * reservadas nem segmentos estranhos). Mais de um canônico diferente → nenhum (ambíguo).
         */
        fun canonical(html: String): String? {
            val head = HEAD.find(html)?.groupValues?.get(1) ?: return null
            val clean = SCRIPT.replace(COMMENT.replace(head, ""), "")
            val found = LINK_TAG.findAll(clean).map { it.groupValues[1] }
                .filter { attrs -> attr(attrs, "rel")?.trim()?.lowercase()?.split(Regex("\\s+"))?.contains("canonical") == true }
                .mapNotNull { attrs -> attr(attrs, "href") }
                .map { it.replace("&amp;", "&") }
                .toList()
            val url = found.distinct().singleOrNull() ?: return null
            val track = SoundCloudUrls.normalizeTrackUrl(url) ?: return null
            val parts = track.removePrefix("https://soundcloud.com/").split('/')
            return track.takeIf { parts.size == 2 && parts.all(SEGMENT::matches) }
        }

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
