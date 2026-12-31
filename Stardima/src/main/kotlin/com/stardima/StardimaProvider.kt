package com.stardima

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.lagradost.nicehttp.NiceResponse
import java.net.URLEncoder

/**
 * ستارديما — إضافة CloudStream عبر الـAPI الرسمي (api.stardima.app)
 * الـAPI لا يحتاج Cloudflare، يعمل بترويسات موقعة بسيطة.
 */
class StardimaProvider : MainAPI() {
    override var mainUrl = API_BASE
    override var name = "ستارديما"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Cartoon)

    companion object {
        // روابط الـAPI — إذا تغير السيرفر يجي الجديد من /api/app/info
        const val API_BASE = "https://f5f-efgeg59852-zfz2d-mmltizwwcvb5567r2r63e-zd46.stardima.app"
        const val USER_AGENT = "jcartoonApp/1.0.9 (Android)"
        const val API_KEY = "vGIu8q9aap55zyANSD3jvmbttClhuRmykbQjzsIQxoWloFmp29W2qqdTSrwR"
        const val API_SECRET = "Anass_king_Secret_aghyol_Key"
        const val APP_VERSION = "1.0.9"

        val gson = Gson()

        fun signedHeaders(): Map<String, String> {
            val ts = (System.currentTimeMillis() / 1000).toString()
            return mapOf(
                "User-Agent" to USER_AGENT,
                "X-API-KEY" to API_KEY,
                "X-Timestamp" to ts,
                "X-Secure-Token" to "${ts}_${APP_VERSION}_${API_SECRET}",
                "X-App-Version" to APP_VERSION,
                "X-App-Name" to "stardima",
                "X-Platform" to "Android 13",
                "X-Device" to "Xiaomi Mi TV Stick",
                "Accept" to "application/json",
                "Accept-Language" to "ar",
                "Accept-Country" to "SA",
                "Referer" to "$API_BASE/"
            )
        }

        fun apiUrl(path: String, params: Map<String, String> = emptyMap()): String {
            val sb = StringBuilder("$API_BASE$path")
            if (params.isNotEmpty()) {
                sb.append("?")
                sb.append(params.entries.joinToString("&") {
                    "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
                })
            }
            return sb.toString()
        }
    }

    private fun getJson(path: String, params: Map<String, String> = emptyMap()): Map<String, Any?> {
        val res = app.get(apiUrl(path, params), headers = signedHeaders())
        return gson.fromJson(res.text, Map::class.java) as Map<String, Any?>
    }

    // ------------------------------------------------------------------
    // الصفحة الرئيسية
    // ------------------------------------------------------------------
    override val mainPage = mainPageOf(
        "$API_BASE/api/series" to "مسلسلات وكرتون",
        "$API_BASE/api/movies" to "أفلام",
        "$API_BASE/api/searchByOption" to "الأعلى تقييماً"
    )

    private fun parseVideoMap(m: Map<String, Any?>): SearchResponse? {
        val id = (m["id"] as? Double)?.toInt() ?: return null
        val title = (m["title"] as? String)?.trim() ?: return null
        val poster = m["poster_url"] as? String ?: m["poster"] as? String
        val url = "$API_BASE/api/video/$id"
        val isSeries = (m["type"] as? String)?.equals("series", true) == true ||
                m["seasons"] != null
        return if (isSeries)
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) { this.posterUrl = poster }
        else
            newMovieSearchResponse(title, url, TvType.Movie) { this.posterUrl = poster }
    }

    private fun videosFrom(root: Map<String, Any?>): List<SearchResponse> {
        val out = ArrayList<SearchResponse>()
        val candidates = listOfNotNull(
            root["videos"], root["data"], root["results"]
        )
        for (c in candidates) {
            @Suppress("UNCHECKED_CAST")
            val list = (c as? List<Map<String, Any?>>) ?: continue
            list.forEach { parseVideoMap(it)?.let { sr -> out.add(sr) } }
            if (out.isNotEmpty()) break
        }
        return out
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val params = if (request.name == "الأعلى تقييماً")
            mapOf("page" to page.toString(), "option" to "rating", "order" to "desc")
        else mapOf("page" to page.toString(), "per_page" to "24")

        val root = getJson(request.data.removePrefix(API_BASE), params)
        val items = videosFrom(root)

        return newHomePageResponse(request.name, items)
    }

    // ------------------------------------------------------------------
    // البحث
    // ------------------------------------------------------------------
    override suspend fun search(query: String): List<SearchResponse> {
        val root = getJson("/api/search", mapOf("q" to query, "page" to "1"))
        return videosFrom(root)
    }

    // ------------------------------------------------------------------
    // تفاصيل العمل
    // ------------------------------------------------------------------
    @Suppress("UNCHECKED_CAST")
    private fun asMapList(any: Any?): List<Map<String, Any?>> {
        return (any as? List<Map<String, Any?>>) ?: emptyList()
    }

    override suspend fun load(url: String): LoadResponse {
        val videoId = url.substringAfterLast("/api/video/").substringBefore("/").trim()
        val root = getJson("/api/video/$videoId")
        val data = (root["data"] as? Map<String, Any?>) ?: root
        val video = (data["video"] as? Map<String, Any?>) ?: data

        val title = (video["title"] as? String) ?: "Unknown"
        val poster = video["poster_url"] as? String ?: video["poster"] as? String
        val plot = video["description"] as? String ?: video["overview"] as? String
        val year = (video["year"] as? Double)?.toInt()
        val rating = (video["rating"] as? Double)
        val isSeries = video["seasons"] != null ||
                (video["type"] as? String)?.equals("series", true) == true

        if (!isSeries) {
            return newMovieLoadResponse(title, url, TvType.Movie, "$videoId") {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.score = rating
            }
        }

        val seasonsList = asMapList(video["seasons"])
        val episodes = ArrayList<Episode>()

        for (s in seasonsList) {
            val seasonId = (s["id"] as? Double)?.toInt() ?: continue
            val seasonName = s["name"] as? String ?: "موسم ${seasonId}"
            val seasonNumber = (s["season_number"] as? Double)?.toInt() ?: 1
            val epRoot = getJson("/api/episodes/$seasonId")
            val epList = epRoot["data"] as? List<Map<String, Any?>>
                ?: epRoot["episodes"] as? List<Map<String, Any?>>
                ?: emptyList()
            epList.forEachIndexed { i, e ->
                val epId = (e["id"] as? Double)?.toInt() ?: return@forEachIndexed
                val epNum = (e["episode_number"] as? Double)?.toInt() ?: (i + 1)
                val epTitle = (e["title"] as? String)?.takeIf { it.isNotBlank() }
                    ?: "الحلقة $epNum"
                episodes.add(
                    Episode(
                        data = "$epId",
                        name = epTitle,
                        season = seasonNumber,
                        episode = epNum,
                        posterUrl = e["thumbnail_url"] as? String ?: poster
                    )
                )
            }
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.score = rating
            this.showSeasonLists = true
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
        // data = episode id أو movie id
        val serversRoot = getJson("/api/episodes/${data}/servers")
        val serversData = (serversData(serversRoot) ?: serversRoot)
        val servers = asMapList(serversData["servers"])

        var found = false
        for (s in servers) {
            val label = s["label"] as? String ?: "Server"
            val link = s["url"] as? String ?: continue
            if (link.isBlank()) continue

            // hyperwatching (السيرفر الرئيسي) — رابط مباشر أو صفحة watch
            if (link.contains("hyperwatching.com")) {
                resolveHyperwatching(link, label, callback)?.let { found = true }
                continue
            }

            // سيرفرات خارجية — CloudStream يستخرجها تلقائياً
            found = true
            loadExtractor(link, "$mainUrl/", subtitleCallback, callback)
        }

        // رابط المشاهدة المباشر watch_url
        val watch = serversData["watch_url"] as? String
        if (watch != null && watch.contains("hyperwatching.com/watch/")) {
            resolveHyperwatching(watch, "Main", callback)?.let { found = found || it }
        }

        return found
    }

    private fun serversData(root: Map<String, Any?>): Map<String, Any?>? {
        return root as? Map<String, Any?>
    }

    /** hyperwatching: صفحة watch تحتوي linkId، ثم /embed/{hash}/server/{id}/url يعطي الرابط النهائي */
    private suspend fun resolveHyperwatching(
        watchUrl: String,
        label: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        try {
            val origin = Regex("https?://[^/]+").find(watchUrl)?.value
                ?: "https://v2.hyperwatching.com"
            val hashId = watchUrl.substringAfterLast("/watch/").trim()

            // نفحص صفحة المشاهدة لاستخراج معرفات السيرفرات
            val page = app.get(watchUrl, headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Linux; Android 13)",
                "Referer" to "https://v2.hyperwatching.com/"
            )).text

            // روابط m3u8/mp4 مباشرة داخل الصفحة
            Regex("(https?://[^\"'\\s]+\\.(?:m3u8|mp4)[^\"'\\s]*)").findAll(page)
                .forEach { m ->
                    val u = m.groupValues[1]
                    callback.invoke(
                        newExtractorLink(
                            source = "Hyperwatching",
                            name = label,
                            url = u
                        ) {
                            this.type = if (u.endsWith(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            this.referer = "$origin/"
                        }
                    )
                }

            // بديل: نمرر صفحة embed للـloadExtractor
            val embedPage = "$origin/embed/$hashId"
            loadExtractor(embedPage, "$origin/", { }, callback)

            return true
        } catch (e: Exception) {
            return false
        }
    }
}
