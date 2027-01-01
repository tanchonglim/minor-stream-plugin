package com.example

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * 低端影视 (ddys.io) — server-rendered PHP site, no API or signing needed.
 *
 * - Listing: /{movie|series|variety|anime}, page 2+ at /{category}/page/{n}
 * - Search:  /search?q={q} (Simplified Chinese only)
 * - Detail:  /movie/{slug} for every category
 * - Play:    the detail page embeds `const allSources = [{id, name, url, quality, format}]`, where url is
 *            either a bare m3u8 or "label$m3u8#label$m3u8#..."
 */
class DdysProvider : MainAPI() {
    override var mainUrl = "https://ddys.io"
    override var name = "低端影视"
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
        "series" to "剧集",
        "movie" to "电影",
        "variety" to "综艺",
        "anime" to "动漫",
    )

    private val asianRegions = listOf("中国", "香港", "台湾", "韩国", "日本", "泰国")

    /**
     * Cards count their sources as "在线：2" / "网盘：1" (no colon in search results). Those without 在线
     * only have cloud-drive downloads, which can't play here.
     */
    private fun Element.isPlayable() = select("span").any { onlineRegex.matches(it.text().trim()) }

    private fun Element.toSearchResult(): SearchResponse? {
        val link = selectFirst("h3 a[href^=/movie/]") ?: return null
        val title = link.text().trim().ifEmpty { return null }
        return newMovieSearchResponse(title, fixUrl(link.attr("href")), TvType.Movie) {
            this.posterUrl = fixUrlNull(selectFirst("img")?.attr("src")?.ifBlank { null })
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/${request.data}" + if (page > 1) "/page/$page" else ""
        val cards = app.get(url, headers = headers).document.select(".movie-card")
        val items = cards.filter { it.isPlayable() }
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        return newHomePageResponse(
            list = HomePageList(name = request.name, list = items, isHorizontalImages = false),
            hasNext = cards.isNotEmpty()
        )
    }

    // ddys only matches Simplified characters, so search the converted query first
    override suspend fun search(query: String): List<SearchResponse> {
        val typed = query.trim()
        val simplified = ChineseConvert.toSimplified(typed)
        val results = searchOnce(simplified)
        return if (results.isEmpty() && simplified != typed) searchOnce(typed) else results
    }

    private suspend fun searchOnce(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        return app.get("$mainUrl/search?q=$q", headers = headers).document.select(".movie-card")
            .filter { it.isPlayable() }
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PlaySource(
        @JsonProperty("id") val id: Long?,
        @JsonProperty("name") val name: String?,
        @JsonProperty("url") val url: String?,
        @JsonProperty("quality") val quality: String?,
        @JsonProperty("format") val format: String?,
    )

    /** One playable entry of a source. [label] is null when the source is a bare URL. */
    private class Entry(val source: PlaySource, val label: String?, val url: String) {
        /** Episode number for plain "第01集" style labels; null for dated or titled ones. */
        val number: Int? = label?.let { numberRegex.find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val key: String = number?.toString() ?: label.orEmpty()
    }

    private val jsonMapper = jacksonObjectMapper()

    private fun parseSources(document: Document): List<List<Entry>> {
        val json = document.select("script").firstNotNullOfOrNull { sourcesRegex.find(it.data())?.groupValues?.get(1) }
            ?: return emptyList()
        return jsonMapper.readValue(json, Array<PlaySource>::class.java).map { source ->
            source.url.orEmpty().split("#").mapNotNull { part ->
                val url = part.substringAfter("$").substringBefore("$").trim()
                val label = if (part.contains("$")) part.substringBefore("$").trim().ifEmpty { null } else null
                if (url.startsWith("http")) Entry(source, label, url) else null
            }
        }.filter { it.isNotEmpty() }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = headers).document
        val slug = url.substringAfter("/movie/").substringBefore("?").trim('/')

        val heading = document.selectFirst("h1")
        val title = heading?.ownText()?.trim()?.ifEmpty { null }
            ?: throw ErrorLoadingException("No title found")
        val poster = fixUrlNull(document.selectFirst("#movie-content-wrap img")?.attr("src")?.ifBlank { null })

        // "2021 · 韩国 · 喜剧 / 爱情"
        val info = heading.nextElementSibling()?.text().orEmpty().split("·").map { it.trim() }
        val year = info.firstOrNull()?.toIntOrNull()
        val isAsian = info.drop(1).any { part -> asianRegions.any { part.contains(it) } }
        val tags = info.takeIf { it.size > 1 }?.last()?.split("/")?.map { it.trim() }?.filter { it.isNotEmpty() }
        val actors = document.select("span").firstOrNull { it.ownText().trim() == "主演：" }
            ?.nextElementSibling()?.text()?.split(" / ")
            ?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.map { ActorData(Actor(it)) }
        val plot = document.selectFirst(".prose")?.text()?.trim()
        val recommendations = document.select(".movie-card").mapNotNull { it.toSearchResult() }
            .filter { it.url != url }
            .distinctBy { it.url }

        val sources = parseSources(document)
        val isSeries = document.select("script[type=application/ld+json]").any { it.data().contains("\"TVSeries\"") }
        val isAnime = isSeries && tags?.contains("动画") == true

        // Anime films are marked TVSeries too, but carry a single unlabelled video
        if (!isSeries || (sources.isNotEmpty() && sources.all { it.size == 1 && it[0].label == null })) {
            // Entries of a film are language versions (国语/粤语), so offer all of them as links
            return newMovieLoadResponse(title, url, if (isAnime) TvType.AnimeMovie else TvType.Movie, "$slug::::::") {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.actors = actors
                this.recommendations = recommendations
                this.comingSoon = sources.isEmpty()
            }
        }

        // Merge lines by episode number when all of them are plainly numbered. Variety shows label the same
        // episode differently on each line, so there every line becomes its own season instead.
        val mergeable = sources.size <= 1 || sources.flatten().all { it.number != null }
        val episodes = if (mergeable) {
            sources.flatten().distinctBy { it.key }.sortedBy { it.number ?: 0 }.mapIndexed { index, entry ->
                newEpisode("$slug::::::${entry.key}") {
                    this.name = entry.label
                    this.episode = entry.number ?: (index + 1)
                }
            }
        } else {
            sources.flatMapIndexed { sourceIndex, entries ->
                entries.distinctBy { it.key }.mapIndexed { index, entry ->
                    newEpisode("$slug:::${entry.source.id}:::${entry.key}") {
                        this.name = entry.label
                        this.season = sourceIndex + 1
                        this.episode = index + 1
                    }
                }
            }
        }

        val type = when {
            isAnime -> TvType.Anime
            isAsian -> TvType.AsianDrama
            else -> TvType.TvSeries
        }
        return newTvSeriesLoadResponse(title, url, type, episodes) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            this.actors = actors
            this.recommendations = recommendations
            if (!mergeable) {
                this.seasonNames = sources.mapIndexed { index, entries ->
                    SeasonData(index + 1, entries[0].source.name ?: "播放源 ${index + 1}")
                }
            }
        }
    }

    /**
     * Many lines are on CDNs that answer 404 outside mainland China. Drop a line only when the server
     * answers with something other than a playlist; keep it when the check itself fails.
     */
    private suspend fun isRefused(url: String): Boolean = try {
        !app.get(url, headers = headers, timeout = 10L).text.trimStart().startsWith("#EXTM3U")
    } catch (_: Exception) {
        false
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // data format: "{slug}:::{sourceId, empty = any}:::{episode key, empty = all}"
        val parts = data.removePrefix(mainUrl).removePrefix("/").split(":::", limit = 3)
        val slug = parts[0].ifEmpty { return false }
        val sourceId = parts.getOrNull(1).orEmpty()
        val key = parts.getOrNull(2).orEmpty()

        // Re-read the page rather than storing URLs in data, since the CDN hosts rotate
        val entries = parseSources(app.get("$mainUrl/movie/$slug", headers = headers).document).flatten()
            .filter { sourceId.isEmpty() || it.source.id.toString() == sourceId }
            .filter { key.isEmpty() || it.key == key }

        val links = entries.amap { entry ->
            // Paths contain raw Chinese characters
            val url = nonAsciiRegex.replace(entry.url) { URLEncoder.encode(it.value, "UTF-8") }
            val isM3u8 = entry.source.format == "m3u8" || url.contains(".m3u8")
            if (isM3u8 && isRefused(url)) return@amap null
            val version = entry.label?.takeIf { key.isEmpty() }?.let { " $it" }.orEmpty()
            newExtractorLink(
                source = this.name,
                name = "$name - ${entry.source.name ?: "线路"}$version",
                url = url,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = "$mainUrl/"
                this.quality = entry.source.quality?.filter { it.isDigit() }?.toIntOrNull()
                    ?: Qualities.Unknown.value
            }
        }.filterNotNull()
        links.forEach(callback)
        return links.isNotEmpty()
    }

    private companion object {
        val onlineRegex = Regex("""在线：?\d+""")
        val sourcesRegex = Regex("""const allSources = (\[.*\]);""")
        val numberRegex = Regex("""^第?(\d{1,4})[集期话]?(?:完结|大结局|完|终)?$""")
        val nonAsciiRegex = Regex("""[^\x00-\x7F]+""")
    }
}
