package com.example

import android.util.Base64
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * uvod.tv is a Vue SPA backed by api-h5.uvod.tv. Every request/response body is
 * "{AES-256-CBC(json, randomKey) base64}.{RSA-PKCS1(randomKey) base64}" (IV "abcdefghijklmnop"),
 * and requests carry X-SIGNATURE = md5("{token}-{lowercase(qs(sorted non-empty params))}-{ts}").
 * Both RSA keys are hardcoded in the site's js/chunk-common bundle (they are one key pair).
 */
class UvodProvider : MainAPI() {
    override var mainUrl = "https://www.uvod.tv"
    override var name = "优视频"
    override var lang = "zh"
    override val hasMainPage = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Documentary,
        TvType.Cartoon
    )

    private val apiUrl = "https://api-h5.uvod.tv"

    override val mainPage = mainPageOf(
        "101" to "电视剧",
        "100" to "电影",
        "102" to "综艺",
        "103" to "动漫",
        "105" to "纪录片",
        "106" to "粤台专区",
        "107" to "儿童",
        "104" to "体育",
    )

    private val mapper = jacksonObjectMapper()

    // ---- crypto -------------------------------------------------------------------------------

    private val serverPublic by lazy {
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.decode(PUBLIC_KEY, Base64.DEFAULT)))
    }
    private val clientPrivate by lazy {
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.decode(PRIVATE_KEY, Base64.DEFAULT)))
    }
    private val ivSpec = IvParameterSpec("abcdefghijklmnop".toByteArray())
    private val keyChars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ1234567890"

    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun encryptBody(plain: String): String {
        val key = (1..32).map { keyChars.random() }.joinToString("")
        val aes = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.toByteArray(), "AES"), ivSpec)
        }
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.ENCRYPT_MODE, serverPublic) }
        return b64(aes.doFinal(plain.toByteArray())) + "." + b64(rsa.doFinal(key.toByteArray()))
    }

    private fun decryptBody(body: String): String {
        val parts = body.trim().trim('"').split(".")
        if (parts.size != 2) throw ErrorLoadingException("Unexpected response")
        val rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.DECRYPT_MODE, clientPrivate) }
        val key = rsa.doFinal(Base64.decode(parts[1], Base64.DEFAULT))
        val aes = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), ivSpec)
        }
        return String(aes.doFinal(Base64.decode(parts[0], Base64.DEFAULT)), Charsets.UTF_8)
    }

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }

    /** Mirrors qs.stringify (RFC 3986, like encodeURIComponent). */
    private fun encodeComponent(s: String) = URLEncoder.encode(s, "UTF-8")
        .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    private suspend fun api(path: String, params: Map<String, Any>): JsonNode {
        val query = params.filterValues { it != 0 && it != "" && it != "0" && it != false }
            .toSortedMap()
            .entries.joinToString("&") { "${encodeComponent(it.key)}=${encodeComponent(it.value.toString())}" }
            .lowercase()
        val ts = System.currentTimeMillis().toString()
        val body = encryptBody(mapper.writeValueAsString(params))
        val text = app.post(
            "$apiUrl$path",
            headers = mapOf(
                "X-TOKEN" to "",
                "X-TIMESTAMP" to ts,
                "X-SIGNATURE" to md5("-$query-$ts"),
                "Origin" to mainUrl,
            ),
            referer = "$mainUrl/",
            requestBody = body.toRequestBody("application/json".toMediaType())
        ).text
        val json = mapper.readTree(decryptBody(text))
        val error = json.path("error").asInt(-1)
        if (error != 0) throw ErrorLoadingException(json.path("message").asText("API error $error"))
        return json.path("data")
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun typeOf(parentCategoryId: Int): TvType = when (parentCategoryId) {
        100 -> TvType.Movie
        103 -> TvType.Anime
        105 -> TvType.Documentary
        107 -> TvType.Cartoon
        else -> TvType.TvSeries
    }

    private fun detailUrl(id: String) = "$mainUrl/play?video_id=$id"

    private fun JsonNode.toSearchResult(): SearchResponse? {
        val id = path("id").asText().ifBlank { return null }
        val title = path("title").asText().ifBlank { return null }
        return newMovieSearchResponse(title, detailUrl(id), typeOf(path("parent_category_id").asInt())) {
            this.posterUrl = path("pic").asText().ifBlank { null }
            this.year = path("year").asText().toIntOrNull()
        }
    }

    // ---- MainAPI ------------------------------------------------------------------------------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = api(
            "/video/list",
            mapOf("parent_category_id" to request.data.toInt(), "page" to page, "pagesize" to PAGE_SIZE)
        )
        val items = data.path("video_list").mapNotNull { it.toSearchResult() }
        val total = data.path("video_total").asInt()
        return newHomePageResponse(
            HomePageList(request.name, items, isHorizontalImages = false),
            hasNext = page * PAGE_SIZE < total
        )
    }

    override suspend fun search(query: String): List<SearchResponse> =
        search(query, 1).items

    // uvod only matches Simplified characters (甄嬛传 works, 甄嬛傳 doesn't), so search the
    // converted query first and fall back to the query as typed.
    override suspend fun search(query: String, page: Int): SearchResponseList {
        val typed = query.trim()
        val simplified = ChineseConvert.toSimplified(typed)
        val results = searchPage(simplified, page)
        return if (page == 1 && results.items.isEmpty() && simplified != typed) searchPage(typed, page) else results
    }

    // Same endpoint as listing, filtered by keyword; the site adds need_fragment=1 for searches
    private suspend fun searchPage(keyword: String, page: Int): SearchResponseList {
        val data = api(
            "/video/list",
            mapOf("keyword" to keyword, "page" to page, "pagesize" to PAGE_SIZE, "need_fragment" to 1)
        )
        val items = data.path("video_list").mapNotNull { it.toSearchResult() }
        val total = data.path("video_total").asInt()
        return newSearchResponseList(items, page * PAGE_SIZE < total)
    }

    override suspend fun load(url: String): LoadResponse {
        val id = Regex("""video_id=(\d+)""").find(url)?.groupValues?.get(1)
            ?: throw ErrorLoadingException("Invalid url")
        val data = api("/video/info", mapOf("id" to id.toInt()))
        val video = data.path("video")
        val title = video.path("title").asText().ifBlank { throw ErrorLoadingException("No title found") }
        val type = typeOf(video.path("parent_category_id").asInt())
        val poster = video.path("pic").asText().ifBlank { null }
        val year = video.path("year").asText().toIntOrNull()
        val plot = video.path("description").asText().trim().ifBlank { null }
        val actors = video.path("starring").asText()
            .split("，", ",", "/", "  ").map { it.trim() }.filter { it.isNotEmpty() }
        val tags = listOf(video.path("region").asText(), video.path("language").asText())
            .filter { it.isNotBlank() }
        val recommendations = data.path("related_list").mapNotNull { it.toSearchResult() }

        // Episode data: "{videoId}:::{fragmentId}:::{quality},{quality}..."
        val fragments = data.path("video_fragment_list").toList()
        val episodes = fragments.mapIndexed { index, frag ->
            val symbol = frag.path("symbol").asText()
            val qualities = frag.path("qualities").joinToString(",") { it.asText() }
            newEpisode("$id:::${frag.path("id").asText()}:::$qualities") {
                this.name = if (symbol.toIntOrNull() != null) "第${symbol}集" else symbol.ifBlank { null }
                this.episode = symbol.toIntOrNull() ?: (index + 1)
            }
        }

        return if (type == TvType.Movie && episodes.size <= 1) {
            newMovieLoadResponse(title, url, type, episodes.firstOrNull()?.data ?: "$id:::0:::") {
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // newEpisode() runs fixUrl() on its data, which prepends "$mainUrl/"
        val parts = data.removePrefix(mainUrl).removePrefix("/").split(":::")
        val videoId = parts.getOrNull(0)?.toIntOrNull() ?: return false
        val fragmentId = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: return false
        val qualities = parts.getOrNull(2).orEmpty().split(",").mapNotNull { it.toIntOrNull() }
            .ifEmpty { listOf(3) }
            .sortedDescending()

        val seen = mutableSetOf<String>()
        var found = false
        // The server may silently fall back to another quality; dedupe by the returned quality
        qualities.amap { quality ->
            val source = try {
                api(
                    "/video/source",
                    mapOf("video_id" to videoId, "video_fragment_id" to fragmentId, "quality" to quality)
                ).path("video_soruce") // sic
            } catch (_: Exception) {
                return@amap
            }
            val url = source.path("url").asText().ifBlank { return@amap }
            val actualQuality = source.path("quality").asInt(quality)
            synchronized(seen) { if (!seen.add("$actualQuality")) return@amap }
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = "$name ${QUALITY_NAMES[actualQuality] ?: ""}".trim(),
                    url = url,
                    type = if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else INFER_TYPE
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = QUALITY_VALUES[actualQuality] ?: Qualities.Unknown.value
                }
            )
            found = true
        }
        return found
    }

    // ---- video host TLS -----------------------------------------------------------------------

    /**
     * The video CDN (*.oledsa.com) serves only its leaf certificate and omits the
     * "SSL.com TLS Issuing RSA CA R1" intermediate. Browsers fetch it via AIA; Android/OkHttp
     * does not, so every stream fails the TLS handshake. Requests to that CDN go through a
     * client that falls back to trusting the bundled intermediate when system validation fails.
     */
    private fun trustManagerFor(keyStore: KeyStore?): X509TrustManager =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(keyStore) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()

    private val videoTrustManager: X509TrustManager by lazy {
        val system = trustManagerFor(null)
        val intermediate = CertificateFactory.getInstance("X.509")
            .generateCertificate(Base64.decode(SSLCOM_INTERMEDIATE, Base64.DEFAULT).inputStream())
        val bundled = trustManagerFor(
            KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("sslcom-tls-issuing-rsa-r1", intermediate)
            }
        )
        object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                system.checkClientTrusted(chain, authType)

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                try {
                    system.checkServerTrusted(chain, authType)
                } catch (e: CertificateException) {
                    bundled.checkServerTrusted(chain, authType)
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> =
                system.acceptedIssuers + bundled.acceptedIssuers
        }
    }

    private val videoClient: OkHttpClient by lazy {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(videoTrustManager), null) }
        app.baseClient.newBuilder()
            .sslSocketFactory(ssl.socketFactory, videoTrustManager)
            .build()
    }

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = Interceptor { chain ->
        val request = chain.request()
        if (request.url.host.endsWith(VIDEO_CDN_DOMAIN)) {
            videoClient.newCall(request).execute()
        } else {
            chain.proceed(request)
        }
    }

    companion object {
        private const val PAGE_SIZE = 24
        private const val VIDEO_CDN_DOMAIN = "oledsa.com"

        private val QUALITY_NAMES = mapOf(1 to "360P", 2 to "480P", 3 to "720P", 4 to "1080P")
        private val QUALITY_VALUES = mapOf(
            1 to Qualities.P360.value,
            2 to Qualities.P480.value,
            3 to Qualities.P720.value,
            4 to Qualities.P1080.value,
        )

        /** DER, base64. CN=SSL.com TLS Issuing RSA CA R1, expires 2032-10-18, from http://cert.ssl.com/SSL.com-TLS-I-RSA-R1.cer */
        private const val SSLCOM_INTERMEDIATE =
            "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"

        private const val PUBLIC_KEY =
            "MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQCeBQWotWOpsuPn3PAA+bcmM8YDfEOzPz7hb/vItV43vBJV2FcM72Hdcv3DccIFuEV9LQ8vcmuetld98eksja9vQ1Ol8rTnjpTpMbd4HedevSuIhWidJdMAOJKDE3AgGFcQvQePs80uXY2JhTLkRn2ICmDR/fb32OwWY3QGOvLcuQIDAQAB"

        private const val PRIVATE_KEY =
            "MIICdwIBADANBgkqhkiG9w0BAQEFAASCAmEwggJdAgEAAoGBAJ4FBai1Y6my4+fc8AD5tyYzxgN8Q7M/PuFv+8i1Xje8ElXYVwzvYd1y/cNxwgW4RX0tDy9ya562V33x6SyNr29DU6XytOeOlOkxt3gd5169K4iFaJ0l0wA4koMTcCAYVxC9B4+zzS5djYmFMuRGfYgKYNH99vfY7BZjdAY68ty5AgMBAAECgYB1rbvHJj5wVF7Rf4Hk2BMDCi9+zP4F8SW88Y6KrDbcPt1QvOonIea56jb9ZCxf4hkt3W6foRBwg86oZo2FtoZcpCJ+rFqUM2/wyV4CuzlL0+rNNSq7bga7d7UVld4hQYOCffSMifyF5rCFNH1py/4Dvswmpi5qljf+dPLSlxXl2QJBAMzPJ/QPAwcf5K5nngQtbZCD3nqDFpRixXH4aUAIZcDzS1RNsHrT61mEwZ/thQC2BUJTQNpGOfgh5Ecd1MnURwsCQQDFhAFfmvK7svkygoKXt55ARNZy9nmme0StMOfdb4Q2UdJjfw8+zQNtKFOM7VhB7ijHcfFuGsE7UeXBe20ng/XLAkEAv9SoT2hgJaQxxUk4MCF8pgddstJlq8Z3uTA7JMa4x+kZfXTm/6TOo6I82VbXZLsYYe8op0lvsoHMFvBSBljV0QJBAKhxyoYRa98dZB5qZRskciaXTlge0WJkkA4vvh3/o757izRlQMgrKTfng1GVfIZFqKtnBiIDWTXQw2N9cnqXtH8CQAx+CD5tl1iT0cMdjvlMg2two3SnpOjpo7gALgumIDHAmsUWhocLtcrnJI032VQSUkNnLq9zEIfmHDz0TPVNHBQ="
    }
}
