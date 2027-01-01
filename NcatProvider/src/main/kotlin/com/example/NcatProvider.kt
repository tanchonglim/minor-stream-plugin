package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Element

/**
 * 网飞猫 (ncat21.com) — server-rendered pages.
 *
 * - Listing: /show/{channel}-----{sort}-{page}.html (sort 2 = 最新)
 * - Detail:  /detail/{id}.html — `.source-item` tabs line up with `.episode-list` blocks
 * - Play:    /play/{id}-{sid}-{eid}.html — `playSource = {src: "...m3u8"}`, empty for app-only lines (4K)
 *
 * Search isn't supported: the site only answers with a token generated for its own search form.
 */
class NcatProvider : MainAPI() {
    override var mainUrl = "https://www.ncat21.com"
    override var name = "网飞猫"
    override var lang = "zh"
    override val hasMainPage = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.AsianDrama,
        TvType.Anime,
    )

    private val posterHost = "https://vres.crw279.com"

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    )

    override val mainPage = mainPageOf(
        "2" to "剧集",
        "1" to "电影",
        "4" to "综艺",
        "3" to "动漫",
        "6" to "短剧",
    )

    private val asianRegions = listOf("中国", "大陆", "香港", "台湾", "韩国", "日本", "泰国")

    /** Covers are lazy-loaded next to a placeholder image; relative paths live on a separate image host. */
    private fun Element.poster(): String? = select("img[data-original]").map { it.attr("data-original") }
        .firstOrNull { it.isNotBlank() && !it.contains("placeholder") }
        ?.let { if (it.startsWith("/") && !it.startsWith("//")) posterHost + it else fixUrlNull(it) }

    private fun Element.toSearchResult(): SearchResponse? {
        // Hidden .v-item-title siblings carry the site's own name
        val title = select(".v-item-title").firstOrNull { !it.attr("style").contains("none") }
            ?.text()?.trim()?.ifEmpty { null } ?: return null
        return newMovieSearchResponse(title, fixUrl(attr("href")), TvType.Movie) {
            this.posterUrl = poster()
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = app.get("$mainUrl/show/${request.data}-----2-$page.html", headers = headers).document
            .select("a.v-item[href^=/detail/]")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
        return newHomePageResponse(
            list = HomePageList(name = request.name, list = items, isHorizontalImages = false),
            hasNext = items.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> = emptyList()

    private class Entry(val path: String, val source: String, val label: String) {
        val number: Int? = numberRegex.find(label)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun List<Entry>.toData() = joinToString(",") { "${it.path}~${it.source}" }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, headers = headers).document
        // Decoy <strong> tags with the site's name surround the real title
        val title = document.select(".detail-title strong").getOrNull(1)?.text()?.trim()?.ifEmpty { null }
            ?: document.title().substringBefore("-").trim().ifEmpty { throw ErrorLoadingException("No title found") }
        val poster = document.selectFirst(".detail-pic")?.poster()

        // Tag links: /show/{channel}-{genre}-{region}-{language}-{year}-{sort}-{page}.html
        val tagLinks = document.select(".detail-tags a")
        val channel = tagLinks.firstNotNullOfOrNull { channelRegex.find(it.attr("href"))?.groupValues?.get(1) }
        val tagTexts = tagLinks.map { it.text().trim() }.filter { it.isNotEmpty() }
        val year = tagTexts.firstNotNullOfOrNull { if (it.length == 4) it.toIntOrNull() else null }
        val isAsian = tagTexts.any { tag -> asianRegions.any { tag.contains(it) } }
        val tags = tagLinks.filter { genreRegex.containsMatchIn(it.attr("href")) }.map { it.text().trim() }
        val actors = document.select(".detail-info-row")
            .firstOrNull { it.selectFirst(".detail-info-row-side")?.text()?.startsWith("演员") == true }
            ?.select("a")?.map { it.text().trim() }?.filter { it.isNotEmpty() }
            ?.map { ActorData(Actor(it)) }
        val plot = document.selectFirst(".detail-desc")?.text()?.trim()

        val sourceNames = document.select(".source-list-box-main .source-item .source-item-label").map { it.text().trim() }
        val entries = document.select(".episode-list-box-main .episode-list").flatMapIndexed { index, list ->
            val source = sourceNames.getOrNull(index)?.ifEmpty { null } ?: "线路${index + 1}"
            list.select("a.episode-item[href^=/play/]").map { Entry(it.attr("href"), source, it.text().trim()) }
        }

        if (channel == "1") {
            return newMovieLoadResponse(title, url, TvType.Movie, entries.toData()) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.actors = actors
                this.comingSoon = entries.isEmpty()
            }
        }

        // Lines agree on plain numbers; dated or titled variety episodes are matched by their label
        val numbered = entries.isNotEmpty() && entries.all { it.number != null }
        val groups = entries.groupBy { it.number?.toString() ?: it.label }.values
            .let { all -> if (numbered) all.sortedBy { it.first().number } else all.toList() }
        val episodes = groups.mapIndexed { index, lines ->
            newEpisode(lines.toData()) {
                this.name = lines.first().label
                this.episode = if (numbered) lines.first().number else index + 1
            }
        }
        val type = when {
            channel == "3" -> TvType.Anime
            channel == "2" && isAsian -> TvType.AsianDrama
            else -> TvType.TvSeries
        }
        return newTvSeriesLoadResponse(title, url, type, episodes) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            this.actors = actors
        }
    }

    private suspend fun fetchStream(path: String): String? = try {
        sourceRegex.find(app.get("$mainUrl$path", headers = headers).text)?.groupValues?.get(1)
            ?.replace("\\/", "/")?.takeIf { it.startsWith("http") }
    } catch (_: Exception) {
        null
    }

    /** True if the line serves a playlist, false if the server refuses it, null if the check itself failed. */
    private suspend fun isPlaylist(url: String): Boolean? = try {
        app.get(url, headers = headers, timeout = 10L).text.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXTM3U")
    } catch (_: Exception) {
        null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // data format: "/play/{id}-{sid}-{eid}.html~{line name},..."
        val lines = data.removePrefix(mainUrl).split(",").filter { it.contains("/play/") }
            .map { it.substringBefore("~") to it.substringAfter("~", "线路") }

        // A title can have close to 20 lines, each on its own page, so fetch them in small batches
        val checked = lines.chunked(6).flatMap { batch ->
            batch.amap { (path, source) ->
                fetchStream(path)?.let { url -> Triple(source, url, if (url.contains(".m3u8")) isPlaylist(url) else true) }
            }.filterNotNull()
        }.distinctBy { it.second }
        // Many lines are region-locked; fall back to unverified ones only if none answered
        val usable = checked.filter { it.third == true }.ifEmpty { checked.filter { it.third == null } }

        usable.forEach { (source, url, _) ->
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "$name - $source",
                    url = url,
                    type = if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.quality = Qualities.Unknown.value
                }
            )
        }
        return usable.isNotEmpty()
    }

    private companion object {
        val channelRegex = Regex("""/show/(\d+)-""")
        val genreRegex = Regex("""/show/\d+-[^-]+-""")
        val numberRegex = Regex("""^第?0*(\d{1,4})[集期话]?(?:完结|大结局|完|终)?$""")
        val sourceRegex = Regex("""playSource\s*=\s*\{\s*src:\s*"([^"]*)"""")
    }
}
