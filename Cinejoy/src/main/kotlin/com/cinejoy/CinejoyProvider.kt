package com.cinejoy

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.interfaces.ECPublicKey

/**
 * Cinejoy (cinejoy.pk) — كتالوج TMDB + بوابة تشفير lumen-gate-v2
 * ECDH P-256 مع مفتاح بوابة ثابت + HKDF-SHA256 + AES-256-GCM.
 */
class CinejoyProvider : MainAPI() {
    override var mainUrl = "https://cinejoy.pk"
    override var name = "Cinejoy"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "en"

    companion object {
        // مفتاح TMDB العام المدمج بموقع cinejoy نفسه
        private const val TMDB_KEY = "8476a7ab80ad76f0936744df0430e67c"
        private const val TMDB_IMG = "https://image.tmdb.org/t/p/w500"
        private const val GATE_URL = "https://api2.wing.st"

        // مفتاح البوابة الثابت P-256 (غير مضغوط، من WASM الموقع)
        private const val GATE_KEY_HEX =
            "045c88a0ae33c683a4872590b04b22f4774a4fe1c6ecf74785c74a919a71207ca94f9e6b5a7854c3aa3b44ee46bc444fea694b9f23bcd80f864ecbef48c1ef6e14"

        private const val GATE_LABEL = "lumen-gate-v2"
        private const val GATE_KEY_ID = 2
        private const val GATE_VERSION = 2
        private const val REQUEST_INFO = "lumen-gate-v2|c2s"
        private const val RESPONSE_INFO = "lumen-gate-v2|s2c"
        private const val AAD_REQ_TYPE = 0x01
        private const val AAD_RES_TYPE = 0x02

        // خوادم افتراضية إذا فشل /servers
        private val DEFAULT_LANES = listOf("Light", "Sirius", "Nebula", "Polaris")

        private val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
    }

    // ------------------------------------------------------------------
    // التشفير
    // ------------------------------------------------------------------

    private fun parseGateKey(): ECPublicKey {
        val raw = GATE_KEY_HEX.hexToBytes()
        // 0x04 || X(32) || Y(32)
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        val spec = params.getParameterSpec(java.security.spec.ECParameterSpec::class.java)
        val kf = KeyFactory.getInstance("EC")
        return kf.generatePublic(ECPublicKeySpec(ECPoint(x, y), spec)) as ECPublicKey
    }

    private fun hkdfSha256(secret: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val extract = Mac.getInstance("HmacSHA256")
        extract.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = extract.doFinal(secret)
        val expand = Mac.getInstance("HmacSHA256")
        expand.init(SecretKeySpec(prk, "HmacSHA256"))
        expand.update(info)
        expand.update(0x01)
        return expand.doFinal()
    }

    private fun gateAAD(pub: ByteArray, direction: Int): ByteArray {
        val out = ArrayList<Byte>(GATE_LABEL.length + 3 + pub.size)
        for (c in GATE_LABEL) out.add(c.code.toByte())
        out.add(0x00)
        out.add(direction.toByte())
        out.add(GATE_KEY_ID.toByte())
        for (b in pub) out.add(b)
        return out.toByteArray()
    }

    private fun aesGcm(
        key: ByteArray,
        nonce: ByteArray,
        data: ByteArray,
        aad: ByteArray,
        encrypt: Boolean
    ): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, nonce)
        )
        cipher.updateAAD(aad)
        return cipher.doFinal(data)
    }

    /** يشفر payload ويرجع (جسم الطلب، مفتاح الرد، AAD الرد) */
    private fun sealRequest(payload: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        val gate = parseGateKey()
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()
        val pub = (kp.public as ECPublicKey).w.let { pt ->
            val enc = ByteArray(65)
            enc[0] = 0x04
            // toByteArray قد يضيف بايت إشارة — نسحب آخر 32 بايت مهمة
            fun put32(src: ByteArray, offset: Int) {
                val trimmed = if (src.size > 32) src.copyOfRange(src.size - 32, src.size) else {
                    val tmp = ByteArray(32)
                    System.arraycopy(src, 0, tmp, 32 - src.size, src.size)
                    tmp
                }
                System.arraycopy(trimmed, 0, enc, offset, 32)
            }
            put32(pt.affineX.toByteArray(), 1)
            put32(pt.affineY.toByteArray(), 33)
            enc
        }

        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(kp.private)
        agreement.doPhase(gate, true)
        val shared = agreement.generateSecret()

        val requestKey = hkdfSha256(shared, pub, REQUEST_INFO.toByteArray())
        val responseKey = hkdfSha256(shared, pub, RESPONSE_INFO.toByteArray())

        val nonce = ByteArray(12)
        SecureRandom().nextBytes(nonce)

        val aadReq = gateAAD(pub, AAD_REQ_TYPE)
        val ct = aesGcm(requestKey, nonce, payload, aadReq, encrypt = true)

        val body = ByteArray(2 + 65 + 12 + ct.size)
        body[0] = GATE_KEY_ID.toByte()
        body[1] = GATE_VERSION.toByte()
        System.arraycopy(pub, 0, body, 2, 65)
        System.arraycopy(nonce, 0, body, 67, 12)
        System.arraycopy(ct, 0, body, 79, ct.size)
        return Triple(body, responseKey, gateAAD(pub, AAD_RES_TYPE))
    }

    private fun openResponse(raw: ByteArray, responseKey: ByteArray, resAad: ByteArray): ByteArray {
        require(raw.size >= 12 + 16) { "cinejoy response malformed" }
        val nonce = raw.copyOfRange(0, 12)
        val ct = raw.copyOfRange(12, raw.size)
        return aesGcm(responseKey, nonce, ct, resAad, encrypt = false)
    }

    private fun String.hexToBytes(): ByteArray {
        val out = ByteArray(length / 2)
        for (i in out.indices) out[i] = ((Character.digit(this[i * 2], 16) shl 4) + Character.digit(this[i * 2 + 1], 16)).toByte()
        return out
    }

    // ------------------------------------------------------------------
    // البوابة
    // ------------------------------------------------------------------

    private suspend fun fetchLanes(): List<String> {
        return try {
            val res = app.get("$GATE_URL/servers", headers = mapOf("Accept" to "application/json", "User-Agent" to UA))
            val arr = JSONObject(res.text).optJSONArray("servers") ?: return DEFAULT_LANES
            val lanes = (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                if (o.optString("status") == "ok") o.optString("name") else null
            }.filter { it.matches(Regex("[A-Za-z0-9_-]{1,40}")) }
            if (lanes.isEmpty()) DEFAULT_LANES else lanes
        } catch (_: Exception) {
            DEFAULT_LANES
        }
    }

    /** يبني JSON يدويا للحفاظ على الترتيب */
    private fun buildPayload(lane: String, kind: String, tmdb: String, season: String?, episode: String?): String {
        val p = StringBuilder()
        p.append("{\"path\":\"/").append(lane).append("/").append(kind).append("\",\"payload\":{\"tmdb\":\"").append(tmdb).append("\"")
        if (!season.isNullOrEmpty()) p.append(",\"season\":\"").append(season).append("\"")
        if (!episode.isNullOrEmpty()) p.append(",\"episode\":\"").append(episode).append("\"")
        p.append("}}")
        return p.toString()
    }

    private suspend fun queryLane(lane: String, kind: String, tmdb: String, season: String?, episode: String?): JSONArray? {
        val payload = buildPayload(lane, kind, tmdb, season, episode)
        val (body, responseKey, resAad) = sealRequest(payload.toByteArray(Charsets.UTF_8))
        val res = app.post(
            "$GATE_URL/g",
            headers = mapOf(
                "User-Agent" to UA,
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/",
                "Content-Type" to "text/plain;charset=UTF-8",
                "Accept" to "*/*"
            ),
            requestBody = body.toRequestBodyRaw()
        )
        if (res.code != 200) return null
        val plain = openResponse(res.body.bytes(), responseKey, resAad)
        val env = JSONObject(String(plain, Charsets.UTF_8))
        if (env.optInt("status", 0) !in 200..299) return null
        return env.optJSONObject("data")?.optJSONArray("stream")
    }

    // ------------------------------------------------------------------
    // TMDB
    // ------------------------------------------------------------------

    private suspend fun tmdbGet(path: String, vararg params: Pair<String, String>): JSONObject? {
        return try {
            val url = StringBuilder("https://api.themoviedb.org/3").append(path)
                .append(if (path.contains('?')) '&' else '?')
                .append("api_key=").append(TMDB_KEY)
            for ((k, v) in params) url.append('&').append(k).append('=').append(java.net.URLEncoder.encode(v, "UTF-8"))
            val res = app.get(url.toString(), headers = mapOf("User-Agent" to UA))
            JSONObject(res.text)
        } catch (_: Exception) {
            null
        }
    }

    private fun tmdbToSearchResponse(o: JSONObject): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        val arr = o.optJSONArray("results") ?: return out
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            val media = r.optString("media_type", if (r.has("title")) "movie" else "tv")
            if (media == "person") continue
            val id = r.optInt("id")
            if (id <= 0) continue
            val title = r.optString(if (media == "movie") "title" else "name")
            if (title.isBlank()) continue
            val poster = r.optString("poster_path").takeIf { it.isNotBlank() }?.let { "$TMDB_IMG$it" }
            if (media == "movie") {
                out.add(newMovieSearchResponse(title, "movie:$id", TvType.Movie) { this.posterUrl = poster })
            } else {
                out.add(newTvSeriesSearchResponse(title, "tv:$id", TvType.TvSeries) { this.posterUrl = poster })
            }
        }
        return out
    }

    private suspend fun tmdbRow(title: String, path: String, tvType: TvType): HomePageList? {
        val o = tmdbGet(path) ?: return null
        val arr = o.optJSONArray("results") ?: return null
        val list = ArrayList<SearchResponse>()
        for (i in 0 until minOf(arr.length(), 20)) {
            val r = arr.getJSONObject(i)
            val id = r.optInt("id")
            if (id <= 0) continue
            val t = r.optString(if (tvType == TvType.Movie) "title" else "name").ifBlank { continue }
            val poster = r.optString("poster_path").takeIf { it.isNotBlank() }?.let { "$TMDB_IMG$it" }
            list.add(
                if (tvType == TvType.Movie) newMovieSearchResponse(t, "movie:$id", TvType.Movie) { this.posterUrl = poster }
                else newTvSeriesSearchResponse(t, "tv:$id", TvType.TvSeries) { this.posterUrl = poster }
            )
        }
        return if (list.isEmpty()) null else HomePageList(title, list)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val rows = ArrayList<HomePageList>()
        tmdbRow("أفلام رائجة", "/trending/movie/day?language=en-US", TvType.Movie)?.let { rows.add(it) }
        tmdbRow("مسلسلات رائجة", "/trending/tv/day?language=en-US", TvType.TvSeries)?.let { rows.add(it) }
        tmdbRow("أفلام الأعلى تقييماً", "/movie/top_rated?language=en-US&page=1", TvType.Movie)?.let { rows.add(it) }
        tmdbRow("مسلسلات الأعلى تقييماً", "/tv/top_rated?language=en-US&page=1", TvType.TvSeries)?.let { rows.add(it) }
        return newHomePageResponse(rows, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val o = tmdbGet("/search/multi?language=en-US&include_adult=false", "query" to query) ?: return emptyList()
        return tmdbToSearchResponse(o)
    }

    // ------------------------------------------------------------------
    // التفاصيل
    // ------------------------------------------------------------------

    private data class CjEp(val id: Int, val season: Int, val episode: Int, val title: String?, val poster: String?)

    override suspend fun load(data: String): LoadResponse {
        // تحليل مرن: يقبل movie:ID أو tv:ID أو رابط كامل أو رقم فقط
        val id = Regex("(\\d+)").find(data)?.groupValues?.get(1)
            ?: throw ErrorLoadingException("بيانات غير معروفة: $data")
        var kind = when {
            data.contains("movie") -> "movie"
            data.contains("tv") || data.contains("series") || data.contains("show") -> "tv"
            else -> null
        }
        if (kind == null) {
            // نجرب النوعين على TMDB
            kind = if (tmdbGet("/movie/$id?language=en-US") != null) "movie" else "tv"
        }

        val o = tmdbGet("/$kind/$id?language=en-US&append_to_response=external_ids") ?: throw ErrorLoadingException("فشل جلب التفاصيل")

        val title = o.optString(if (kind == "movie") "title" else "name").ifBlank { "بدون عنوان" }
        val poster = o.optString("poster_path").takeIf { it.isNotBlank() }?.let { "$TMDB_IMG$it" }
        val backdrop = o.optString("backdrop_path").takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/original$it" }
        val plot = o.optString("overview").takeIf { it.isNotBlank() }
        val year = (o.optString("release_date").ifBlank { o.optString("first_air_date") }).takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()
        val rating = o.optDouble("vote_average", 0.0).takeIf { it > 0 }?.let { Score.from(it.toFloat(), 10) }

        if (kind == "movie") {
            return newMovieLoadResponse(title, "$mainUrl/movie/$id", TvType.Movie, "movie:$id") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.plot = plot
                this.year = year
                this.score = rating
            }
        }

        val seasons = ArrayList<CjEp>()
        val sArr = o.optJSONArray("seasons")
        if (sArr != null) {
            for (i in 0 until sArr.length()) {
                val s = sArr.getJSONObject(i)
                val sNum = s.optInt("season_number", 0)
                if (sNum <= 0) continue // نتخطى specials
                val epO = tmdbGet("/tv/$id/season/$sNum?language=en-US") ?: continue
                val epArr = epO.optJSONArray("episodes") ?: continue
                for (j in 0 until epArr.length()) {
                    val e = epArr.getJSONObject(j)
                    seasons.add(
                        CjEp(
                            e.optInt("id"),
                            sNum,
                            e.optInt("episode_number"),
                            e.optString("name").ifBlank { null },
                            e.optString("still_path").takeIf { it.isNotBlank() }?.let { "$TMDB_IMG$it" }
                        )
                    )
                }
            }
        }
        if (seasons.isEmpty()) throw ErrorLoadingException("لا توجد حلقات")

        return newTvSeriesLoadResponse(title, "$mainUrl/tv/$id", TvType.TvSeries, seasons.map { ep ->
            newEpisode("$id/S${ep.season}E${ep.episode}") {
                this.name = ep.title
                this.season = ep.season
                this.episode = ep.episode
                this.posterUrl = ep.poster
            }
        }) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.plot = plot
            this.year = year
            this.score = rating
        }
    }

    // ------------------------------------------------------------------
    // الروابط
    // ------------------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val isMovie = data.contains("movie")
        val sre = Regex("S(\\d+)E(\\d+)").find(data)
        val id = Regex("(\\d+)").find(data)?.groupValues?.get(1) ?: return true
        var season: String? = null
        var episode: String? = null
        if (sre != null) {
            season = sre.groupValues[1]
            episode = sre.groupValues[2]
        }
        val kind = if (isMovie) "movie" else "series"
        val lanes = fetchLanes()

        for (lane in lanes) {
            try {
                val streams = queryLane(lane, kind, id, season, episode) ?: continue
                for (i in 0 until streams.length()) {
                    val s = streams.getJSONObject(i)
                    val playlist = s.optString("playlist").trim()
                    if (playlist.isEmpty() || !playlist.startsWith("http")) continue
                    val type = s.optString("type", "hls")
                    callback.invoke(newExtractorLink("$lane • ${type.uppercase()}", lane, playlist) {
                        this.type = ExtractorLinkType.M3U8
                        this.referer = mainUrl
                    })
                    // الترجمات
                    val caps = s.optJSONArray("captions")
                    if (caps != null) {
                        for (j in 0 until caps.length()) {
                            val c = caps.getJSONObject(j)
                            val cUrl = c.optString("url")
                            if (cUrl.isBlank() || !cUrl.startsWith("http")) continue
                            val lang = c.optString("language", "en")
                            subtitleCallback.invoke(SubtitleFile(lang, cUrl))
                        }
                    }
                }
            } catch (_: Exception) {
                // خادم فاشل — ننتقل للثاني
            }
        }
        return true
    }
}

/** يلتف على okhttp RequestBody */
private fun ByteArray.toRequestBodyRaw(): okhttp3.RequestBody =
    okhttp3.RequestBody.create(null, this)
