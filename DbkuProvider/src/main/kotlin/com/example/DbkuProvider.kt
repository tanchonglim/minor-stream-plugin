package com.example

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 独播库 (dbku.tv) — MacCMS with the "mytheme"/myui template.
 *
 * - Listing: /vodshow/{typeId}--------{page}---.html
 * - Search:  /vodsearch/-------------.html?wd={q}
 * - Detail:  /voddetail/{vodId}.html — episodes in div#playlist{sid} as /vodplay/{vodId}-{sid}-{nid}.html
 * - Play:    `var player_data = {...}` JSON; encrypt 2 = base64(urlencode(url)), url is a direct m3u8
 */
class DbkuProvider : MainAPI() {
    override var mainUrl = "https://www.dbku.tv"
    override var name = "独播库"
    override var lang = "zh"
    override val hasMainPage = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.AsianDrama,
        TvType.Anime,
    )

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    )

    override val mainPage = mainPageOf(
        "13" to "陆剧",
        "14" to "台泰剧",
        "15" to "日韩剧",
        "1" to "电影",
        "3" to "综艺",
        "4" to "动漫",
        "21" to "短剧",
    )

    private val vodIdRegex = Regex("/voddetail/(\\d+)\\.html")
    private val playHrefRegex = Regex("/vodplay/(\\d+)-(\\d+)-(\\d+)\\.html")
    private val typeIdRegex = Regex("/vodshow/(\\d+)-")

    private fun typeFromId(typeId: Int?): TvType = when (typeId) {
        1 -> TvType.Movie
        4 -> TvType.Anime
        13, 14, 15 -> TvType.AsianDrama
        else -> TvType.TvSeries
    }

    /** Card: `a.myui-vodlist__thumb` carries href, title and the lazy-loaded poster. */
    private fun Element.toSearchResult(): SearchResponse? {
        val href = attr("href").takeIf { vodIdRegex.containsMatchIn(it) } ?: return null
        val title = attr("title").trim().ifEmpty { return null }
        return newMovieSearchResponse(title, fixUrl(href), TvType.Movie) {
            this.posterUrl = fixUrlNull(attr("data-original").ifBlank { null })
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/vodshow/${request.data}--------$page---.html"
        val document = app.get(url, headers = headers).document
        val items = document.select("ul.myui-vodlist a.myui-vodlist__thumb")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        return newHomePageResponse(
            list = HomePageList(name = request.name, list = items, isHorizontalImages = false),
            hasNext = items.isNotEmpty()
        )
    }

    // dbku only matches Simplified characters: 甄嬛传 finds the show, 甄嬛傳 finds nothing.
    // Search the converted query first and fall back to the query as typed.
    override suspend fun search(query: String): List<SearchResponse> {
        val typed = query.trim()
        val simplified = ChineseConvert.toSimplified(typed)
        val results = searchOnce(simplified)
        return if (results.isEmpty() && simplified != typed) searchOnce(typed) else results
    }

    private suspend fun searchOnce(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        val document = app.get("$mainUrl/vodsearch/-------------.html?wd=$q", headers = headers).document
        return document.select("#searchList a.myui-vodlist__thumb")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
    }

    private data class SourceEp(val sid: String, val sourceName: String, val nid: Int, val label: String)

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = headers).document
        val vodId = vodIdRegex.find(url)?.groupValues?.get(1)
            ?: throw ErrorLoadingException("Invalid url")

        val detail = document.selectFirst(".myui-content__detail")
        val title = detail?.selectFirst("h1.title")?.text()?.trim()
            ?: throw ErrorLoadingException("No title found")
        val poster = fixUrlNull(document.selectFirst(".myui-content__thumb img")?.attr("data-original"))

        // <p class="data"><span class="text-muted">分类：</span><a href="/vodshow/13-----------.html">陆剧</a> ... 年份：<a>2026</a>
        val dataRows = detail.select("p.data")
        fun row(label: String) = dataRows.firstOrNull { it.selectFirst("span.text-muted")?.text()?.contains(label) == true }
        val categoryLink = detail.selectFirst("p.data a[href^=/vodshow/]")
        val typeId = typeIdRegex.find(categoryLink?.attr("href").orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        val tags = listOfNotNull(categoryLink?.text()?.trim()?.ifEmpty { null })
        // Year link: /vodshow/{type}-----------{year}.html
        val year = detail.select("p.data a[href^=/vodshow/]")
            .firstNotNullOfOrNull { Regex("-(\\d{4})\\.html$").find(it.attr("href"))?.groupValues?.get(1) }
            ?.toIntOrNull()
        val actors = row("主演")?.select("a")?.map { it.text().trim() }?.filter { it.isNotEmpty() }
        // Description starts with "《title》线上看，共N集，《title》简介:"
        val plot = document.selectFirst("#desc .sketch")?.text()?.trim()
            ?.replace(Regex("^.*?简介[:：]"), "")?.trim()

        // Source tabs (only present when there are multiple lines): href="#playlist{sid}" → name
        val sourceNames = document.select("a[href^=#playlist]").associate {
            it.attr("href").removePrefix("#playlist") to it.text().trim()
        }
        val sourceEps = document.select("div[id^=playlist]").flatMap { div ->
            val sid = div.id().removePrefix("playlist")
            val sourceName = sourceNames[sid]?.ifEmpty { null } ?: "线路$sid"
            div.select("a[href*=/vodplay/]").mapNotNull { a ->
                val nid = playHrefRegex.find(a.attr("href"))?.groupValues?.get(3)?.toIntOrNull()
                    ?: return@mapNotNull null
                SourceEp(sid, sourceName, nid, a.text().trim().ifEmpty { "第${nid}集" })
            }
        }

        // Group the same nid across sources so loadLinks can try every line
        val episodes = sourceEps.groupBy { it.nid }.toSortedMap().map { (nid, eps) ->
            val sources = eps.distinctBy { it.sid }.joinToString(",") { "${it.sid}~${it.sourceName}" }
            newEpisode("$vodId:::$nid:::$sources") {
                this.name = eps.first().label
                this.episode = nid
            }
        }

        val type = typeFromId(typeId)
        // "{category}热播" sidebar: one poster card + a text-only ranked list
        val recommendations = document.select(".myui-vodlist__media a.myui-vodlist__thumb, .myui-vodlist__text a[title]")
            .mapNotNull { it.toSearchResult() }
            .filter { it.url != url }
            .distinctBy { it.url }

        return if (type == TvType.Movie && episodes.size <= 1) {
            newMovieLoadResponse(title, url, type, episodes.firstOrNull()?.data ?: "$vodId:::1:::") {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.recommendations = recommendations
                this.actors = actors?.map { ActorData(Actor(it)) }
            }
        } else {
            newTvSeriesLoadResponse(title, url, type, episodes) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.recommendations = recommendations
                this.actors = actors?.map { ActorData(Actor(it)) }
            }
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PlayerData(
        @JsonProperty("url") val url: String?,
        @JsonProperty("encrypt") val encrypt: Int?,
        @JsonProperty("from") val from: String?,
    )

    private val jsonMapper = jacksonObjectMapper()

    // Not AppUtils.tryParseJson: it's inline and built for JVM 11, which can't inline into our JVM 1.8 target
    private fun parsePlayer(json: String): PlayerData? = try {
        jsonMapper.readValue(json, PlayerData::class.java)
    } catch (_: Exception) {
        null
    }

    /** Extracts the `player_data={...}` (or legacy `player_aaaa`) JSON blob by walking braces. */
    private fun extractPlayer(html: String): PlayerData? {
        val markerIdx = html.indexOf("player_data").takeIf { it >= 0 }
            ?: html.indexOf("player_aaaa").takeIf { it >= 0 }
            ?: return null
        val start = html.indexOf('{', markerIdx)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var i = start
        while (i < html.length) {
            val c = html[i]
            if (inString) {
                if (c == '\\') i++ else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> if (--depth == 0) return parsePlayer(html.substring(start, i + 1))
            }
            i++
        }
        return null
    }

    private fun decodeUrl(player: PlayerData): String? {
        val raw = player.url?.takeIf { it.isNotBlank() } ?: return null
        return when (player.encrypt) {
            1 -> URLDecoder.decode(raw, "UTF-8")
            2 -> URLDecoder.decode(base64Decode(raw), "UTF-8")
            else -> raw
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // data format: "{vodId}:::{nid}:::{sid}~{name},{sid}~{name},..."
        val parts = data.removePrefix(mainUrl).removePrefix("/").split(":::")
        val vodId = parts.getOrNull(0) ?: return false
        val nid = parts.getOrNull(1) ?: return false
        val sources = parts.getOrNull(2).orEmpty().split(",").filter { it.isNotBlank() }
            .map { it.substringBefore("~") to it.substringAfter("~", "") }
            .ifEmpty { listOf("1" to "") }

        var found = false
        sources.amap { (sid, sourceName) ->
            val playUrl = "$mainUrl/vodplay/$vodId-$sid-$nid.html"
            val player = try {
                extractPlayer(app.get(playUrl, headers = headers).text)
            } catch (_: Exception) {
                null
            } ?: return@amap
            val url = decodeUrl(player) ?: return@amap
            val label = sourceName.ifBlank { "线路$sid" }

            if (url.contains(".m3u8") || url.contains(".mp4")) {
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = if (sources.size > 1) "$name - $label" else name,
                        url = url,
                        type = if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$mainUrl/"
                        this.quality = Qualities.Unknown.value
                    }
                )
                found = true
            } else if (loadExtractor(url, playUrl, subtitleCallback, callback)) {
                found = true
            }
        }
        return found
    }
}
