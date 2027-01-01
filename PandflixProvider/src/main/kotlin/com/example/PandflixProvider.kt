package com.example

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder

/**
 * PandFlix (pandflix.com) — Nuxt site with an open JSON API.
 *
 * - Listing: /api/vod/list?type={type}&page={n} → {total, page, limit, items: [...]}
 * - Search:  /api/vod/search?q={q} → {items: [...]}
 * - Detail:  /api/vod/detail/{id} → includes sources: [{id, name, kind, episodes: [{name, url}]}]
 */
class PandflixProvider : MainAPI() {
    override var mainUrl = "https://pandflix.com"
    override var name = "PandFlix"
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
        "5" to "短剧",
    )

    private val asianRegions = listOf("中国", "大陆", "香港", "台湾", "韩国", "日本", "泰国")

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ListResponse(@JsonProperty("items") val items: List<Vod>?)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Vod(
        @JsonProperty("id") val id: Long?,
        @JsonProperty("name") val name: String?,
        @JsonProperty("typeName") val typeName: String?,
        @JsonProperty("picture") val picture: String?,
        @JsonProperty("backdrop") val backdrop: String?,
        @JsonProperty("year") val year: String?,
        @JsonProperty("area") val area: String?,
        @JsonProperty("actors") val actors: String?,
        @JsonProperty("content") val content: String?,
        @JsonProperty("sources") val sources: List<Source>?,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Source(
        @JsonProperty("id") val id: String?,
        @JsonProperty("name") val name: String?,
        @JsonProperty("episodes") val episodes: List<SourceEpisode>?,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SourceEpisode(
        @JsonProperty("name") val name: String?,
        @JsonProperty("url") val url: String?,
    )

    private class Entry(val source: Source, val label: String, val url: String) {
        /** Episode number for plain "第01集" style labels; null for dated or titled ones. */
        val number: Int? = numberRegex.find(label)?.groupValues?.get(1)?.toIntOrNull()
        val key: String = number?.toString() ?: label
    }

    private val jsonMapper = jacksonObjectMapper()

    private fun Vod.toSearchResult(): SearchResponse? {
        val title = name?.trim()?.ifEmpty { null } ?: return null
        return newMovieSearchResponse(title, "$mainUrl/vod/${id ?: return null}", TvType.Movie) {
            this.posterUrl = fixUrlNull(picture?.ifBlank { null })
        }
    }

    private suspend fun fetchList(url: String): List<SearchResponse> =
        jsonMapper.readValue(app.get(url, headers = headers).text, ListResponse::class.java)
            .items.orEmpty().mapNotNull { it.toSearchResult() }.distinctBy { it.url }

    private suspend fun fetchDetail(id: String): Vod =
        jsonMapper.readValue(app.get("$mainUrl/api/vod/detail/$id", headers = headers).text, Vod::class.java)

    private fun Vod.entries(): List<List<Entry>> = sources.orEmpty().map { source ->
        source.episodes.orEmpty().mapNotNull { ep ->
            // Some lines are web player pages (.html), which the app can't play
            ep.url?.trim()?.takeIf { it.startsWith("http") && mediaRegex.containsMatchIn(it) }
                ?.let { Entry(source, ep.name.orEmpty().trim(), it) }
        }
    }.filter { it.isNotEmpty() }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = fetchList("$mainUrl/api/vod/list?type=${request.data}&page=$page")
        return newHomePageResponse(
            list = HomePageList(name = request.name, list = items, isHorizontalImages = false),
            hasNext = items.isNotEmpty()
        )
    }

    // Titles are indexed in Simplified Chinese, so search the converted query first
    override suspend fun search(query: String): List<SearchResponse> {
        val typed = query.trim()
        val simplified = ChineseConvert.toSimplified(typed)
        val results = searchOnce(simplified)
        return if (results.isEmpty() && simplified != typed) searchOnce(typed) else results
    }

    private suspend fun searchOnce(query: String) =
        fetchList("$mainUrl/api/vod/search?q=${URLEncoder.encode(query, "UTF-8")}")

    override suspend fun load(url: String): LoadResponse {
        val id = idRegex.find(url)?.groupValues?.get(1) ?: throw ErrorLoadingException("Invalid url")
        val vod = fetchDetail(id)
        val title = vod.name?.trim()?.ifEmpty { null } ?: throw ErrorLoadingException("No title found")
        val poster = fixUrlNull(vod.picture?.ifBlank { null })
        val backdrop = fixUrlNull(vod.backdrop?.ifBlank { null })
        val year = vod.year?.toIntOrNull()
        val plot = vod.content?.trim()?.ifEmpty { null }
        val typeName = vod.typeName.orEmpty()
        val actors = vod.actors?.split(",", "，")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.map { ActorData(Actor(it)) }

        val sources = vod.entries()
        if (typeName.contains("电影")) {
            return newMovieLoadResponse(title, url, TvType.Movie, "$id::::::") {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.actors = actors
                this.comingSoon = sources.isEmpty()
            }
        }

        // Merge lines by episode number when all of them are plainly numbered. Variety shows label the same
        // episode differently on each line, so there every line becomes its own season instead.
        val mergeable = sources.size <= 1 || sources.flatten().all { it.number != null }
        val episodes = if (mergeable) {
            sources.flatten().distinctBy { it.key }.sortedBy { it.number ?: 0 }.mapIndexed { index, entry ->
                newEpisode("$id::::::${entry.key}") {
                    this.name = entry.label
                    this.episode = entry.number ?: (index + 1)
                }
            }
        } else {
            sources.flatMapIndexed { sourceIndex, entries ->
                entries.distinctBy { it.key }.mapIndexed { index, entry ->
                    newEpisode("$id:::${entry.source.id}:::${entry.key}") {
                        this.name = entry.label
                        this.season = sourceIndex + 1
                        this.episode = index + 1
                    }
                }
            }
        }
        val isAsian = asianRegions.any { vod.area.orEmpty().contains(it) }
        val type = when {
            typeName.contains("动漫") -> TvType.Anime
            typeName.contains("剧") && isAsian -> TvType.AsianDrama
            else -> TvType.TvSeries
        }
        return newTvSeriesLoadResponse(title, url, type, episodes) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.plot = plot
            this.actors = actors
            if (!mergeable) {
                this.seasonNames = sources.mapIndexed { index, entries ->
                    SeasonData(index + 1, entries[0].source.displayName())
                }
            }
        }
    }

    /** "src1" → "线路1" */
    private fun Source.displayName() = name?.replace("src", "线路")?.ifBlank { null } ?: id ?: "线路"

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
        // data format: "{id}:::{sourceId, empty = any}:::{episode key, empty = all}"
        val parts = data.removePrefix(mainUrl).removePrefix("/").split(":::", limit = 3)
        val id = parts[0].ifEmpty { return false }
        val sourceId = parts.getOrNull(1).orEmpty()
        val key = parts.getOrNull(2).orEmpty()

        val entries = fetchDetail(id).entries().flatten()
            .filter { sourceId.isEmpty() || it.source.id == sourceId }
            .filter { key.isEmpty() || it.key == key }
            .distinctBy { it.url }
        // Many lines are region-locked; fall back to unverified ones only if none answered
        val checked = entries.chunked(10).flatMap { batch ->
            batch.amap { it to if (it.url.contains(".m3u8")) isPlaylist(it.url) else true }
        }
        val usable = checked.filter { it.second == true }.ifEmpty { checked.filter { it.second == null } }

        usable.forEach { (entry, _) ->
            val version = entry.label.takeIf { key.isEmpty() && it.isNotEmpty() }?.let { " $it" }.orEmpty()
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "$name - ${entry.source.displayName()}$version",
                    url = entry.url,
                    type = if (entry.url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.quality = Qualities.Unknown.value
                }
            )
        }
        return usable.isNotEmpty()
    }

    private companion object {
        val mediaRegex = Regex("""\.(?:m3u8|mp4)""")
        val idRegex = Regex("""/vod/(\d+)""")
        val numberRegex = Regex("""^第?0*(\d{1,4})[集期话]?(?:完结|大结局|完|终)?$""")
    }
}
