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
 * 蛋蛋赞影院 (dandanzan.org) — server-rendered pages plus one JSON endpoint for playback.
 *
 * - Listing: /{dianying|dianshiju|zongyi|dongman}/?page={n}
 * - Search:  /so?q={q} (matches Simplified and Traditional)
 * - Detail:  /{category}/{id}.html — episodes are `li.play-btn[ep_slug]`, newest first
 * - Play:    /fetch_plays/{id}/{ep_slug} → {video_plays: [{play_data (m3u8), src_site}], html_content: "<option>..."}
 */
class DandanzanProvider : MainAPI() {
    override var mainUrl = "https://dandanzan.org"
    override var name = "蛋蛋赞影院"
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
        "dianshiju" to "剧集",
        "dianying" to "电影",
        "zongyi" to "综艺",
        "dongman" to "动漫",
    )

    private val asianRegions = listOf("大陆", "中国", "香港", "台湾", "韩国", "日本", "泰国")

    private fun Element.toSearchResult(): SearchResponse? {
        val link = selectFirst("h2 a[href]") ?: return null
        val href = link.attr("href").takeIf { detailRegex.containsMatchIn(it) } ?: return null
        val title = link.text().trim().ifEmpty { return null }
        return newMovieSearchResponse(title, fixUrl(href), TvType.Movie) {
            this.posterUrl = fixUrlNull(selectFirst("img")?.attr("src")?.ifBlank { null })
        }
    }

    private suspend fun fetchCards(url: String): List<SearchResponse> =
        app.get(url, headers = headers).document.select(".lists-content li")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = fetchCards("$mainUrl/${request.data}/?page=$page")
        return newHomePageResponse(
            list = HomePageList(name = request.name, list = items, isHorizontalImages = false),
            hasNext = items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> =
        fetchCards("$mainUrl/so?q=${URLEncoder.encode(query.trim(), "UTF-8")}")

    override suspend fun load(url: String): LoadResponse {
        val (category, id) = detailRegex.find(url)?.destructured ?: throw ErrorLoadingException("Invalid url")
        val document = app.get(url, headers = headers).document

        val header = document.selectFirst(".product-header")
        val title = header?.selectFirst("h1")?.text()?.trim()?.ifEmpty { null }
            ?: throw ErrorLoadingException("No title found")
        val poster = fixUrlNull(header.selectFirst("img.thumb")?.attr("src")?.ifBlank { null })
        val year = Regex("""\((\d{4})\)""").find(header.select("> span").text())?.groupValues?.get(1)?.toIntOrNull()

        // <div class="product-excerpt">主演： <span><a>..</a></span></div>
        val rows = header.select(".product-excerpt")
        fun row(label: String) = rows.firstOrNull { it.ownText().trim().startsWith(label) }?.selectFirst("span")
        fun links(label: String) = row(label)?.select("a")?.map { it.text().trim() }?.filter { it.isNotEmpty() }
        val tags = links("类型")
        val actors = links("主演")?.map { ActorData(Actor(it)) }
        val plot = row("剧情简介")?.text()?.trim()
        val isAsian = links("制片国家").orEmpty().any { region -> asianRegions.any { region.contains(it) } }
        val recommendations = document.select(".list-like li").mapNotNull { it.toSearchResult() }
            .filter { it.url != url }
            .distinctBy { it.url }

        // "other" (获取播放) collects lines that match no listed version, "yu_gao_pian" is the trailer
        val buttons = document.select("#eps-ul li[ep_slug]").map { it.attr("ep_slug") to it.text().trim() }.reversed()
        val numbered = buttons.filter { (slug, _) -> episodeRegex.containsMatchIn(slug) }

        if (category == "dianying" || numbered.isEmpty()) {
            // A film's buttons are versions (HD, TC, ...), so offer all of them as links
            val slugs = buttons.map { it.first }.filter { it != "yu_gao_pian" }
            val type = if (category == "dongman") TvType.AnimeMovie else TvType.Movie
            return newMovieLoadResponse(title, url, type, "$id:::${slugs.joinToString(",")}") {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.actors = actors
                this.recommendations = recommendations
                this.comingSoon = slugs.isEmpty()
            }
        }

        val episodes = numbered.mapIndexed { index, (slug, label) ->
            newEpisode("$id:::$slug") {
                this.name = label
                // Dated variety episodes (20261231b) have no number of their own
                this.episode = slug.removePrefix("ep").takeIf { slug.startsWith("ep") }?.toIntOrNull() ?: (index + 1)
            }
        }
        val type = when {
            category == "dongman" -> TvType.Anime
            category == "dianshiju" && isAsian -> TvType.AsianDrama
            else -> TvType.TvSeries
        }
        return newTvSeriesLoadResponse(title, url, type, episodes) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            this.actors = actors
            this.recommendations = recommendations
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class VideoPlay(
        @JsonProperty("play_data") val playData: String?,
        @JsonProperty("src_site") val srcSite: String?,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PlaysResponse(
        @JsonProperty("video_plays") val videoPlays: List<VideoPlay>?,
        @JsonProperty("html_content") val htmlContent: String?,
    )

    private val jsonMapper = jacksonObjectMapper()

    /** Returns (label, url) for every line of one episode or version. */
    private suspend fun fetchPlays(id: String, slug: String): List<Pair<String, String>> = try {
        val json = app.get(
            "$mainUrl/fetch_plays/$id/$slug",
            headers = headers + ("X-Requested-With" to "XMLHttpRequest"),
            referer = "$mainUrl/"
        ).text
        val response = jsonMapper.readValue(json, PlaysResponse::class.java)
        // <option value="{index}">LZ 第01集</option>
        val labels = Jsoup.parse(response.htmlContent.orEmpty()).select("option")
            .associate { it.attr("value") to it.text().trim() }
        response.videoPlays.orEmpty().mapIndexedNotNull { index, play ->
            val raw = play.playData?.trim().orEmpty()
            val url = if (raw.startsWith("http%3A", ignoreCase = true) || raw.startsWith("https%3A", ignoreCase = true)) {
                URLDecoder.decode(raw, "UTF-8")
            } else raw
            if (!url.startsWith("http")) return@mapIndexedNotNull null
            (labels[index.toString()]?.ifEmpty { null } ?: play.srcSite ?: "线路${index + 1}") to url
        }
    } catch (_: Exception) {
        emptyList()
    }

    /** True if the line serves a playlist, false if the server refuses it, null if the check itself failed. */
    private suspend fun isPlaylist(url: String): Boolean? = try {
        app.get(url, headers = headers, referer = "$mainUrl/", timeout = 10L).text.trimStart('\uFEFF', ' ', '\r', '\n')
            .startsWith("#EXTM3U")
    } catch (_: Exception) {
        null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // data format: "{id}:::{ep_slug},{ep_slug},..."
        val parts = data.removePrefix(mainUrl).removePrefix("/").split(":::")
        val id = parts[0].ifEmpty { return false }
        val slugs = parts.getOrNull(1).orEmpty().split(",").filter { it.isNotBlank() }

        val lines = slugs.amap { fetchPlays(id, it) }.flatten().distinctBy { it.second }
        // Many lines are region-locked (403/404), so offer the ones that answer with a playlist.
        // If none do, fall back to those whose check failed without a clear refusal.
        val checked = lines.amap { it to if (it.second.contains(".m3u8")) isPlaylist(it.second) else true }
        val usable = checked.filter { it.second == true }.ifEmpty { checked.filter { it.second == null } }

        usable.forEach { (line, _) ->
            val (label, url) = line
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "$name - $label",
                    url = url,
                    type = if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                }
            )
        }
        return usable.isNotEmpty()
    }

    private companion object {
        val detailRegex = Regex("""/(dianying|dianshiju|zongyi|dongman)/(\d+)\.html""")
        val episodeRegex = Regex("""^(?:ep)?\d+""")
    }
}
