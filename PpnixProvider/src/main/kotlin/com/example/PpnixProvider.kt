package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import okhttp3.Interceptor
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.nodes.Element
import java.net.URLEncoder

class PpnixProvider : MainAPI() {
    override var mainUrl = "https://www.ppnix.com"
    override var name = "PPnix"
    override var lang = "zh"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    )

    // Listing path: /cn/{movie|tv}/{genre}-{country}--{page-1}-.html
    override val mainPage = mainPageOf(
        "movie/-" to "电影",
        "tv/-" to "电视剧",
        "tv/-中国大陆" to "国产剧",
        "tv/-韩国" to "韩剧",
        "tv/-美国" to "美剧",
        "tv/-日本" to "日剧",
        "movie/-中国大陆" to "华语电影",
    )

    private val infoIdRegex = Regex("""infoid\s*=\s*(\d+)""")
    private val m3u8ListRegex = Regex("""m3u8\s*=\s*\[([^\]]*)]""")
    private val subRegex = Regex("""sub\s*=\s*'([^']*)'""")
    private val quotedRegex = Regex("""'([^']*)'""")

    private fun Element.toSearchResult(): SearchResponse? {
        val a = selectFirst("a.thumbnail") ?: return null
        val href = a.attr("href").ifBlank { return null }
        val title = selectFirst("h2")?.text()?.trim()?.ifEmpty { null }
            ?: a.selectFirst("img")?.attr("alt")?.trim()?.ifEmpty { null }
            ?: return null
        val type = if (href.contains("/tv/")) TvType.TvSeries else TvType.Movie
        return newMovieSearchResponse(title, fixUrl(href), type) {
            this.posterUrl = a.selectFirst("img")?.attr("src")
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (cat, filter) = request.data.split("/", limit = 2)
        val url = "$mainUrl/cn/$cat/$filter--${page - 1}-.html"
        val document = app.get(url, headers = headers).document
        val items = document.select(".lists-content li")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        val hasNext = document.selectFirst(".pagination li.next-page a") != null
        return newHomePageResponse(
            HomePageList(request.name, items, isHorizontalImages = false),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> =
        search(query, 1).items

    // Page 1: /cn/search/{word}--.html, page n: /cn/search/{word}-{n-1}-.html (24 per page)
    override suspend fun search(query: String, page: Int): SearchResponseList {
        // The site's own search replaces "-" (its path separator) with spaces
        val word = URLEncoder.encode(query.trim().replace("-", " "), "UTF-8").replace("+", "%20")
        val pageSegment = if (page <= 1) "" else "${page - 1}"
        val document = app.get("$mainUrl/cn/search/$word-$pageSegment-.html", headers = headers).document
        val items = document.select(".lists-content li")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        val hasNext = document.selectFirst(".pagination li.next-page a") != null
        return newSearchResponseList(items, hasNext)
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = headers).document
        val html = document.html()

        val infoId = infoIdRegex.find(html)?.groupValues?.get(1)
            ?: throw ErrorLoadingException("No infoid found")
        val params = m3u8ListRegex.find(html)?.groupValues?.get(1)
            ?.let { list -> quotedRegex.findAll(list).map { it.groupValues[1] }.filter { it.isNotBlank() }.toList() }
            .orEmpty()
        val subs = subRegex.find(html)?.groupValues?.get(1)
            ?.split("|")?.filter { it.isNotBlank() }?.joinToString(",").orEmpty()

        val header = document.selectFirst("header.product-header")
        val h1 = header?.selectFirst("h1.product-title")
        val title = h1?.ownText()?.trim()?.ifEmpty { null }
            ?: throw ErrorLoadingException("No title found")
        val year = h1.selectFirst("span")?.text()?.trim('(', ')', ' ')?.toIntOrNull()
        val poster = header.selectFirst("img.thumb")?.attr("src")

        // Each row is "{label}：<span>{value}</span>"
        val meta = header.select(".product-excerpt").associate { row ->
            row.ownText().trim().trimEnd('：', ':') to row.selectFirst("span")
        }
        val actors = meta["主演"]?.select("a")?.map { it.text().trim() }
        val tags = meta["类型"]?.select("a")?.map { it.text().trim() }
        val plot = meta["简介"]?.text()?.trim()

        val recommendations = document.select(".list-like .lists-content li")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

        val isTv = url.contains("/tv/")
        return if (!isTv && params.size <= 1) {
            val param = params.firstOrNull() ?: "1080P"
            newMovieLoadResponse(title, url, TvType.Movie, "$infoId:::$param:::$subs") {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.recommendations = recommendations
                this.actors = actors?.map { ActorData(Actor(it)) }
            }
        } else {
            val episodes = params.mapIndexed { index, param ->
                newEpisode("$infoId:::$param:::$subs") {
                    this.name = if (param.toIntOrNull() != null) "第${param}集" else param
                    this.episode = param.toIntOrNull() ?: (index + 1)
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.recommendations = recommendations
                this.actors = actors?.map { ActorData(Actor(it)) }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // data format: "{infoId}:::{param}:::{lang},{lang},..."
        val parts = data.split(":::")
        val infoId = parts.getOrNull(0) ?: return false
        val param = parts.getOrNull(1) ?: return false
        val subs = parts.getOrNull(2).orEmpty().split(",").filter { it.isNotBlank() }

        subs.forEach { lang ->
            val label = when (lang) {
                "cn" -> "中文(简体)"
                "tw" -> "中文(繁體)"
                "en" -> "English"
                else -> lang
            }
            subtitleCallback.invoke(
                newSubtitleFile(label, "$mainUrl/info/subtitle/$infoId/$param/$lang.srt")
            )
        }

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = this.name,
                url = "$mainUrl/info/m3u8/$infoId/$param.m3u8",
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "$mainUrl/"
                this.quality = if (param == "1080P") Qualities.P1080.value else Qualities.Unknown.value
            }
        )
        return true
    }

    /**
     * The playlist's AES-128 key URI (`/info/m3u8/key`) returns 32 ASCII chars; only the first 16
     * bytes are the key (hls.js truncates). ExoPlayer would use all 32 as an AES-256 key, so trim it.
     */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        return Interceptor { chain ->
            val url = chain.request().url
            val response = chain.proceed(chain.request())
            val body = response.body
            if (body != null && url.host.endsWith("ppnix.com") && url.encodedPath.endsWith("/key") && response.isSuccessful) {
                val bytes = body.bytes()
                val key = if (bytes.size > 16) bytes.copyOf(16) else bytes
                response.newBuilder().body(key.toResponseBody(body.contentType())).build()
            } else {
                response
            }
        }
    }
}
