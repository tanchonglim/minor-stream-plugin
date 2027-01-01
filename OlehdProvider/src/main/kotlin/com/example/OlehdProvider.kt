package com.example

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * 欧乐影院 (olehdtv.com) — MacCMS site that streams from its own hosts, so lines work overseas.
 *
 * - Listing: /index.php/vod/show/id/{type}/page/{n}.html
 * - Search:  /index.php/vod/search/wd/{q}.html (Simplified Chinese only)
 * - Detail:  /index.php/vod/detail/id/{id}.html — free episodes in #playlistbox, members-only ones in #vplaylistbox
 * - Play:    /index.php/vod/play/id/{id}/sid/{sid}/nid/{nid}.html — `player_aaaa` JSON
 */
class OlehdProvider : MainAPI() {
    override var mainUrl = "https://www.olehdtv.com"
    override var name = "欧乐影院"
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
        "2" to "剧集",
        "1" to "电影",
        "3" to "综艺",
        "4" to "动漫",
    )

    private val asianRegions = listOf("大陆", "中国", "香港", "台湾", "韩国", "日本", "泰国")

    private fun Element.toSearchResult(): SearchResponse? {
        val thumb = selectFirst("a.vodlist_thumb[href*=/vod/detail/]") ?: return null
        val title = thumb.attr("title").trim().ifEmpty { return null }
        return newMovieSearchResponse(title, fixUrl(thumb.attr("href")), TvType.Movie) {
            this.posterUrl = fixUrlNull(thumb.attr("data-original").ifBlank { null })
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = app.get("$mainUrl/index.php/vod/show/id/${request.data}/page/$page.html", headers = headers).document
            .select("li.vodlist_item")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        return newHomePageResponse(
            list = HomePageList(name = request.name, list = items, isHorizontalImages = false),
            hasNext = items.isNotEmpty()
        )
    }

    // The site only matches Simplified characters
    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(ChineseConvert.toSimplified(query.trim()), "UTF-8").replace("+", "%20")
        val html = app.get("$mainUrl/index.php/vod/search/wd/$q.html", headers = headers).text
        // Without a match, the page lists recent updates in the same markup
        if (html.contains("暂无相关视频")) return emptyList()
        return Jsoup.parse(html)
            .select("li.searchlist_item")
            // Leave out the site's adult section
            .filterNot { it.selectFirst(".info_right")?.text()?.contains("午夜") == true }
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val id = detailRegex.find(url)?.groupValues?.get(1) ?: throw ErrorLoadingException("Invalid url")
        val document = app.get(url, headers = headers).document
        val title = document.selectFirst(".content_detail h2.title")?.ownText()?.trim()?.ifEmpty { null }
            ?: document.title().substringBefore("_").trim().ifEmpty { throw ErrorLoadingException("No title found") }
        val poster = fixUrlNull(document.selectFirst(".content_thumb a[data-original]")?.attr("data-original")?.ifBlank { null })

        fun links(kind: String) = document.select(".content_detail a[href*=/vod/search/$kind/]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }
        val year = links("year").firstOrNull()?.toIntOrNull()
        val isAsian = links("area").any { area -> asianRegions.any { area.contains(it) } }
        val tags = links("class")
        val actors = links("actor").distinct().map { ActorData(Actor(it)) }
        val plot = document.selectFirst(".content_desc.full_text, #desc .full_text")?.text()?.trim()?.ifEmpty { null }
            ?: document.select(".content_detail li.desc").firstOrNull()?.ownText()?.trim()
        // The navigation highlights the title's category
        val category = document.selectFirst("li.active a[href*=/vod/type/id/]")?.attr("href")
            ?.let { typeRegex.find(it)?.groupValues?.get(1) }

        // Same episode on several lines → "{id}:::{nid}:::{sid},{sid}"
        val episodes = document.select("ul.content_playlist a[href*=/vod/play/]")
            .filter { a -> a.parents().none { it.id() == "vplaylistbox" } }
            .mapNotNull { a ->
                playRegex.find(a.attr("href"))?.destructured?.let { (sid, nid) -> Triple(nid.toInt(), sid, a.text().trim()) }
            }
            .groupBy { it.first }.toSortedMap()
            .map { (nid, lines) -> Triple(nid, lines.map { it.second }.distinct().joinToString(","), lines.first().third) }

        if (category == "1") {
            val data = episodes.joinToString("|") { "${it.first}:::${it.second}" }
            return newMovieLoadResponse(title, url, TvType.Movie, "$id|$data") {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.actors = actors
                this.comingSoon = episodes.isEmpty()
            }
        }
        val type = when {
            category == "4" -> TvType.Anime
            category == "2" && isAsian -> TvType.AsianDrama
            else -> TvType.TvSeries
        }
        return newTvSeriesLoadResponse(title, url, type, episodes.map { (nid, sids, label) ->
            newEpisode("$id|$nid:::$sids") {
                this.name = label
                this.episode = nid
            }
        }) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            this.actors = actors
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PlayerData(
        @JsonProperty("url") val url: String?,
        @JsonProperty("encrypt") val encrypt: Int?,
    )

    private val jsonMapper = jacksonObjectMapper()

    private fun extractUrl(html: String): String? {
        val start = html.indexOf("player_aaaa").takeIf { it >= 0 }?.let { html.indexOf('{', it) }
            ?.takeIf { it >= 0 } ?: return null
        // Jackson stops at the end of the first JSON value, so the trailing script is ignored
        val player = jsonMapper.readValue(html.substring(start), PlayerData::class.java)
        val raw = player.url?.takeIf { it.isNotBlank() } ?: return null
        return when (player.encrypt) {
            1 -> URLDecoder.decode(raw, "UTF-8")
            2 -> URLDecoder.decode(base64Decode(raw), "UTF-8")
            else -> raw
        }.takeIf { it.startsWith("http") }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // data format: "{id}|{nid}:::{sid},{sid}|..."
        val parts = data.removePrefix(mainUrl).removePrefix("/").split("|")
        val id = parts[0].ifEmpty { return false }
        val lines = parts.drop(1).flatMap { part ->
            val nid = part.substringBefore(":::")
            part.substringAfter(":::", "").split(",").filter { it.isNotBlank() }.map { it to nid }
        }

        val urls = lines.amap { (sid, nid) ->
            try {
                extractUrl(app.get("$mainUrl/index.php/vod/play/id/$id/sid/$sid/nid/$nid.html", headers = headers).text)
            } catch (_: Exception) {
                null
            }
        }.filterNotNull().distinct()
        urls.forEachIndexed { index, url ->
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = if (urls.size > 1) "$name - 线路${index + 1}" else name,
                    url = url,
                    type = if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                }
            )
        }
        return urls.isNotEmpty()
    }

    private companion object {
        val detailRegex = Regex("""/vod/detail/id/(\d+)""")
        val typeRegex = Regex("""/vod/type/id/(\d+)""")
        val playRegex = Regex("""/sid/(\d+)/nid/(\d+)""")
    }
}
