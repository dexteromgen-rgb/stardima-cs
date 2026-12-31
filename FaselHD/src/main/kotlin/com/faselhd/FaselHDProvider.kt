package com.faselhd

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.nicehttp.requestCreator
import org.jsoup.nodes.Element

class FaselHDProvider : MainAPI() {
    override var lang = "ar"
    override var mainUrl = "https://www.faselhd.cc"
    private val alternativeUrl = "https://faselhd.pro"
    override var name = "FaselHD"
    override val usesWebView = true
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie, TvType.AsianDrama, TvType.Anime)

    private val cfKiller = CloudflareKiller()

    private fun String.getIntFromText(): Int? {
        return Regex("""\d+""").find(this)?.groupValues?.firstOrNull()?.toIntOrNull()
    }

    private suspend fun getDoc(url: String): org.jsoup.nodes.Document {
        return try {
            val r = app.get(url, interceptor = cfKiller, timeout = 120)
            r.document
        } catch (e: Exception) {
            app.get(url.replace(mainUrl, alternativeUrl), interceptor = cfKiller, timeout = 120).document
        }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val a = select("div.postDiv a").firstOrNull() ?: return null
        val url = a.attr("href")
        val img = a.select("div img").firstOrNull() ?: return null
        val posterUrl = img.attr("data-src").ifEmpty { img.attr("src") }
        val title = img.attr("alt").ifEmpty { select(".h1").first()?.text() ?: return null }
        val quality = select(".quality").first()?.text()?.replace("1080p |-".toRegex(), "")
        val clean = title.replace("الموسم \\S+|برنامج|فيلم|مترجم|اون لاين|مسلسل|مشاهدة|انمي|أنمي|الحلقة \\d+".toRegex(), "").trim()
        val type = if (title.contains("فيلم")) TvType.Movie else TvType.TvSeries
        return newMovieSearchResponse(clean, url, type) {
            this.posterUrl = posterUrl
            this.quality = getQualityFromString(quality)
            this.posterHeaders = mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124 Safari/537.36")
        }
    }

    override val mainPage = mainPageOf(
        "$mainUrl/all-movies/page/" to "جميع الأفلام",
        "$mainUrl/movies_top_views/page/" to "الأفلام الأعلى مشاهدة",
        "$mainUrl/dubbed-movies/page/" to "الأفلام المدبلجة",
        "$mainUrl/movies_top_imdb/page/" to "الأفلام الأعلى تقييماً IMDB",
        "$mainUrl/series/page/" to "مسلسلات",
        "$mainUrl/recent_series/page/" to "المضاف حديثاً",
        "$mainUrl/anime/page/" to "الأنمي",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = getDoc(request.data + page)
        val list = doc.select("div[id=\"postList\"] div[class=\"col-xl-2 col-lg-2 col-md-3 col-sm-3\"]")
            .mapNotNull { it.toSearchResponse() }
        return newHomePageResponse(request.name, list)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = getDoc("$mainUrl/?s=${query.replace(" ", "+")}")
        return doc.select("div[id=\"postList\"] div[class=\"col-xl-2 col-lg-2 col-md-3 col-sm-3\"]")
            .mapNotNull { it.toSearchResponse() }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = getDoc(url)
        val isSeries = doc.select("div.epAll").isNotEmpty()
        val posterUrl = doc.select("div.posterImg img").attr("src")
            .ifEmpty { doc.select("div.seasonDiv.active img").attr("data-src") }

        val year = doc.select("div[id=\"singleList\"] div[class=\"col-xl-6 col-lg-6 col-md-6 col-sm-6\"]")
            .firstOrNull { it.text().contains("سنة|موعد".toRegex()) }?.text()?.getIntFromText()

        val title = doc.select("title").text().replace(" - فاصل إعلاني", "")
            .replace("الموسم \\S+|برنامج|فيلم|مترجم|اون لاين|مسلسل|مشاهدة|انمي|أنمي|$year".toRegex(), "").trim()

        val duration = doc.select("div[id=\"singleList\"] div[class=\"col-xl-6 col-lg-6 col-md-6 col-sm-6\"]")
            .firstOrNull { it.text().contains("مدة|توقيت".toRegex()) }?.text()?.getIntFromText()

        val tags = doc.select("div[id=\"singleList\"] div[class=\"col-xl-6 col-lg-6 col-md-6 col-sm-6\"]:contains(تصنيف) a").map { it.text() }
        val recommendations = doc.select("div#postList div.postDiv").mapNotNull { it.toSearchResponse() }
        val synopsis = doc.select("div.singleDesc p").text()
        val posterHeaders = mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124 Safari/537.36", "Referer" to "$mainUrl/")

        return if (!isSeries) {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = posterUrl
                this.year = year
                this.plot = synopsis
                this.duration = duration
                this.tags = tags
                this.recommendations = recommendations
                this.posterHeaders = posterHeaders
            }
        } else {
            val episodes = ArrayList<Episode>()
            val seasonNum = doc.select("div.seasonDiv.active div.title").text().getIntFromText() ?: 1
            doc.select("div.epAll a").map {
                episodes.add(
                    newEpisode(it.attr("href")) {
                        this.name = it.text()
                        this.season = seasonNum
                        this.episode = it.text().getIntFromText()
                    }
                )
            }
            doc.select("div[id=\"seasonList\"] div[class=\"col-xl-2 col-lg-3 col-md-6\"] div.seasonDiv")
                .not(".active").apmap { s ->
                    val id = s.attr("onclick").replace(".*\\/\\?p=|'".toRegex(), "")
                    if (id.isBlank()) return@apmap
                    val sdoc = getDoc("$mainUrl/?p=$id")
                    val snum = sdoc.select("div.seasonDiv.active div.title").text().getIntFromText() ?: seasonNum
                    sdoc.select("div.epAll a").map {
                        episodes.add(
                            newEpisode(it.attr("href")) {
                                this.name = it.text()
                                this.season = snum
                                this.episode = it.text().getIntFromText()
                            }
                        )
                    }
                }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes.distinctBy { it.data }.sortedBy { it.episode }) {
                this.duration = duration
                this.posterUrl = posterUrl
                this.year = year
                this.plot = synopsis
                this.tags = tags
                this.recommendations = recommendations
                this.posterHeaders = posterHeaders
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = getDoc(data)
        listOf(
            doc.select(".downloadLinks a").attr("href") to "download",
            doc.select("iframe[name=\"player_iframe\"]").attr("src") to "iframe"
        ).apmap { (url, method) ->
            if (url.isBlank()) return@apmap
            if (method == "download") {
                try {
                    val player = app.post(url, interceptor = cfKiller, referer = mainUrl, timeout = 120).document
                    val dl = player.select("div.dl-link a").attr("href")
                    if (dl.isNotBlank()) {
                        callback.invoke(
                            ExtractorLink(
                                this.name,
                                this.name + " تحميل",
                                dl,
                                this.mainUrl,
                                Qualities.Unknown.value
                            )
                        )
                    }
                } catch (e: Exception) { /* ignore */ }
            } else {
                try {
                    val webView = WebViewResolver(
                        Regex("""master\.m3u8""")
                    ).resolveUsingWebView(
                        requestCreator("GET", url, referer = mainUrl)
                    ).first
                    if (webView != null) {
                        M3u8Helper.generateM3u8(
                            this.name,
                            webView.url.toString(),
                            referer = mainUrl
                        ).toList().forEach(callback)
                    }
                } catch (e: Exception) { /* ignore */ }
            }
        }
        return true
    }
}
