package com.ihavenotv

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Element
import java.net.URLEncoder

class IHaveNoTVProvider : MainAPI() {
    override var mainUrl = "https://ihavenotv.com"
    override var name = "I Have No TV"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(
        TvType.Documentary,
        TvType.TvSeries,
    )

    override val mainPage = mainPageOf(
        "/latest" to "Latest",
        "/recommended" to "Recommended",
        "/category/nature" to "Nature",
        "/category/science" to "Science",
        "/category/history" to "History",
        "/category/astronomy" to "Astronomy",
        "/category/physics" to "Physics",
        "/category/technology" to "Technology",
        "/category/environment" to "Environment",
        "/category/brain" to "Brain & Psychology",
        "/category/economics" to "Economics",
        "/category/health" to "Health",
        "/category/people" to "People",
        "/category/music" to "Music",
        "/category/creativity" to "Creativity",
        "/category/design" to "Design",
        "/category/math" to "Math",
        "/category/travel" to "Travel",
        "/category/lifehack" to "Lifehack",
    )

    data class SuggestItem(
        @JsonProperty("type") val type: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("series") val series: String? = null,
        @JsonProperty("thumb") val thumb: String? = null,
        @JsonProperty("url") val url: String? = null,
    )

    data class VimeoPlayerConfig(
        @JsonProperty("request") val request: VimeoRequest? = null,
    )

    data class VimeoRequest(
        @JsonProperty("files") val files: VimeoFiles? = null,
        @JsonProperty("text_tracks") val textTracks: List<VimeoTextTrack> = emptyList(),
    )

    data class VimeoFiles(
        @JsonProperty("progressive") val progressive: List<VimeoProgressive> = emptyList(),
        @JsonProperty("hls") val hls: VimeoHls? = null,
    )

    data class VimeoProgressive(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("quality") val quality: String? = null,
        @JsonProperty("height") val height: Int? = null,
    )

    data class VimeoHls(
        @JsonProperty("default_cdn") val defaultCdn: String? = null,
        @JsonProperty("cdns") val cdns: Map<String, VimeoCdn> = emptyMap(),
    )

    data class VimeoCdn(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("avc_url") val avcUrl: String? = null,
    )

    data class VimeoTextTrack(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("lang") val lang: String? = null,
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest,
    ): HomePageResponse {
        val url = if (page <= 1) "$mainUrl${request.data}" else "$mainUrl${request.data}?page=$page"
        val doc = app.get(url, headers = defaultHeaders).document
        val items = doc.select("article.card").mapNotNull { it.toSearchResponse() }
        val hasNext = doc.selectFirst("nav.pager a[rel=next]") != null

        return newHomePageResponse(
            list = listOf(HomePageList(request.name, items, isHorizontalImages = true)),
            hasNext = hasNext,
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$mainUrl/search?q=$encoded&page=$page"
        val doc = app.get(url, headers = defaultHeaders).document
        val results = doc.select("article.card").mapNotNull { it.toSearchResponse() }
        val hasNext = doc.selectFirst("nav.pager a[rel=next]") != null
        return newSearchResponseList(results, hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val body = app.get("$mainUrl/suggest?term=$encoded", headers = defaultHeaders).text
        val suggested = tryParseJson<List<SuggestItem>>(body)
            .orEmpty()
            .filter { it.type == "video" && !it.url.isNullOrBlank() && !it.title.isNullOrBlank() }
            .map { item ->
                val fullUrl = fixUrl(item.url!!)
                val poster = upgradeThumb(fixUrlNull(item.thumb))
                newMovieSearchResponse(item.title!!.trim(), fullUrl, TvType.Documentary) {
                    this.posterUrl = poster
                }
            }
        return if (suggested.isNotEmpty()) suggested else search(query, 1)?.items
    }

    override suspend fun load(url: String): LoadResponse? {
        val fullUrl = fixUrl(url)
        val doc = app.get(fullUrl, headers = defaultHeaders).document

        if (fullUrl.contains("/series/")) {
            val head = doc.selectFirst("header.series-head")
            val (rawTitle, seriesYear) = parseH1TitleAndYear(head?.selectFirst("h1") ?: doc.selectFirst("h1"))
                ?: return null
            val poster = upgradeThumb(
                fixUrlNull(
                    head?.selectFirst("img.series-image")?.attr("src")
                        ?: doc.selectFirst("meta[property=og:image]")?.attr("content"),
                ),
            )
            val plot = head?.selectFirst(".description")?.text()?.trim()
                ?: doc.selectFirst(".description")?.text()?.trim()

            val episodes = doc.select(".grid.numbered article.card").mapIndexedNotNull { idx, el ->
                val epHref = el.selectFirst("a.thumb")?.attr("href")
                    ?: el.selectFirst("h3 a")?.attr("href")
                    ?: return@mapIndexedNotNull null
                val epTitle = el.attr("data-title").ifBlank {
                    el.selectFirst("h3 a")?.text().orEmpty()
                }.trim()
                if (epTitle.isBlank()) return@mapIndexedNotNull null
                val epThumb = upgradeThumb(extractCardThumb(el))
                val epDesc = el.selectFirst("p.synopsis")?.text()?.trim()
                val durationMin = parseDurationMinutes(el.attr("data-duration"))
                val badge = el.selectFirst("p.meta strong")?.text()?.trim().orEmpty()
                val (seasonNum, epNum) = parseSeasonEpisode(badge, idx + 1)

                newEpisode(fixUrl(epHref)) {
                    this.name = epTitle
                    this.season = seasonNum
                    this.episode = epNum
                    this.posterUrl = epThumb
                    this.description = epDesc
                    this.runTime = durationMin
                }
            }

            return newTvSeriesLoadResponse(rawTitle, fullUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = poster
                this.year = seriesYear
                this.plot = plot
            }
        }

        // Documentary watch page
        val (baseTitle, h1Year) = parseH1TitleAndYear(doc.selectFirst("h1")) ?: return null

        val vMeta = doc.selectFirst(".video-meta")
        val metaYear = vMeta?.select("span")
            ?.mapNotNull { it.text().trim().toIntOrNull() }
            ?.firstOrNull { it in 1900..2100 }
        val year = h1Year ?: metaYear
        val categoryName = vMeta?.selectFirst("a.category")?.text()?.trim()
        val seriesEl = vMeta?.selectFirst("a[href^=/series/]")
        val seriesTitleText = seriesEl?.text()?.trim().orEmpty()
        val title = if (seriesTitleText.isNotBlank() &&
            !baseTitle.contains(seriesTitleText, ignoreCase = true) &&
            baseTitle.matches(Regex("""^(?:Episode|Part)\s+\d+.*""", RegexOption.IGNORE_CASE))
        ) {
            "$seriesTitleText - $baseTitle"
        } else {
            baseTitle
        }

        val poster = upgradeThumb(
            fixUrlNull(doc.selectFirst("meta[property=og:image]")?.attr("content")),
        )
        val plot = doc.selectFirst(".description")?.text()?.trim()

        val tagList = doc.select(".tags a[rel=tag]")
            .mapNotNull { it.text().trim().removePrefix("#").trim().ifBlank { null } }
            .distinct()
        val tags = if (!categoryName.isNullOrBlank() && tagList.none { it.equals(categoryName, true) }) {
            listOf(categoryName) + tagList
        } else {
            tagList
        }

        val durationMin = parseIsoDurationMinutes(doc.html())

        val recommendations = buildList {
            if (seriesEl != null) {
                val seriesHref = fixUrl(seriesEl.attr("href"))
                val seriesTitle = seriesEl.text().trim()
                if (seriesTitle.isNotBlank()) {
                    add(
                        newTvSeriesSearchResponse("Series: $seriesTitle", seriesHref, TvType.TvSeries) {
                            this.posterUrl = poster
                        },
                    )
                }
            }
            doc.select("article.card").mapNotNull { it.toSearchResponse() }
                .distinctBy { it.url }
                .filterNot { it.url == fullUrl }
                .forEach { add(it) }
        }

        return newMovieLoadResponse(title, fullUrl, TvType.Documentary, fullUrl) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.year = year
            this.plot = plot
            this.duration = durationMin
            if (tags.isNotEmpty()) this.tags = tags
            if (recommendations.isNotEmpty()) this.recommendations = recommendations
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val pageUrl = fixUrl(data)
        val doc = app.get(pageUrl, headers = defaultHeaders).document
        var found = false

        // 1. Direct SRT subtitle tracks hosted on ihavenotv.com
        doc.select(".actions a[href*=virtualFilePath]").forEach { el ->
            val href = el.attr("href")
            if (href.contains("%2FSrt%2F", ignoreCase = true) ||
                href.contains("/Srt/", ignoreCase = true) ||
                href.endsWith(".srt", ignoreCase = true)
            ) {
                subtitleCallback.invoke(newSubtitleFile("English", fixUrl(href)))
            }
        }

        // 2. Embedded video player iframe(s)
        val iframes = doc.select("div.player iframe, .video-wrapper iframe, iframe[src]")
            .mapNotNull { it.attr("src").trim().ifBlank { null } }
            .distinct()

        for (rawSrc in iframes) {
            val embedUrl = when {
                rawSrc.startsWith("//") -> "https:$rawSrc"
                rawSrc.startsWith("/") -> fixUrl(rawSrc)
                else -> rawSrc
            }
            val lower = embedUrl.lowercase()

            when {
                lower.contains("abyssplayer.com") ||
                    lower.contains("abyss.to") ||
                    lower.contains("abysscdn.com") -> {
                    AbyssPlayerExtractor().getUrl(embedUrl, pageUrl, subtitleCallback, callback)
                    found = true
                }

                lower.contains("vimeo.com") -> {
                    if (extractVimeo(embedUrl, pageUrl, subtitleCallback, callback)) {
                        found = true
                    } else if (loadExtractor(embedUrl, pageUrl, subtitleCallback, callback)) {
                        found = true
                    }
                }

                else -> {
                    if (loadExtractor(embedUrl, pageUrl, subtitleCallback, callback)) {
                        found = true
                    }
                }
            }
        }

        return found
    }

    private suspend fun extractVimeo(
        embedUrl: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val html = runCatching {
            app.get(
                embedUrl,
                headers = mapOf(
                    "User-Agent" to defaultHeaders["User-Agent"]!!,
                    "Referer" to referer,
                ),
            ).text
        }.getOrNull() ?: return false

        val cfgMatch = Regex("""window\.playerConfig\s*=\s*(\{.*?\})\s*;""").find(html)
            ?: Regex("""var\s+config\s*=\s*(\{.*?\})\s*;""").find(html)
            ?: return false

        val config = tryParseJson<VimeoPlayerConfig>(cfgMatch.groupValues[1]) ?: return false
        val files = config.request?.files ?: return false
        var emitted = false

        for (prog in files.progressive.sortedByDescending { it.height ?: 0 }) {
            val mp4Url = prog.url?.takeIf { it.isNotBlank() } ?: continue
            val qualityLabel = prog.quality ?: prog.height?.let { "${it}p" } ?: "Unknown"
            callback.invoke(
                newExtractorLink(
                    source = "Vimeo",
                    name = "Vimeo $qualityLabel",
                    url = mp4Url,
                    type = ExtractorLinkType.VIDEO,
                ) {
                    this.quality = getQualityFromName(qualityLabel)
                    this.referer = "https://player.vimeo.com/"
                },
            )
            emitted = true
        }

        val hls = files.hls
        val preferredCdn = hls?.defaultCdn?.let { hls.cdns[it] } ?: hls?.cdns?.values?.firstOrNull()
        val hlsUrl = preferredCdn?.avcUrl ?: preferredCdn?.url
        if (!hlsUrl.isNullOrBlank()) {
            callback.invoke(
                newExtractorLink(
                    source = "Vimeo",
                    name = "Vimeo HLS",
                    url = hlsUrl,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.quality = Qualities.P1080.value
                    this.referer = "https://player.vimeo.com/"
                },
            )
            emitted = true
        }

        for (track in config.request.textTracks) {
            val subUrl = track.url?.takeIf { it.isNotBlank() } ?: continue
            val fullSub = if (subUrl.startsWith("http")) subUrl else "https://player.vimeo.com$subUrl"
            subtitleCallback.invoke(newSubtitleFile(track.lang ?: "English", fullSub))
        }

        return emitted
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = selectFirst("a.thumb")?.attr("href")?.ifBlank { null }
            ?: selectFirst("h3 a")?.attr("href")?.ifBlank { null }
            ?: attr("data-slug").ifBlank { null }?.let { "/$it" }
            ?: return null

        val title = attr("data-title").ifBlank {
            selectFirst("h3 a")?.text().orEmpty()
        }.trim()
        if (title.isBlank()) return null

        val fullUrl = fixUrl(href)
        val poster = upgradeThumb(extractCardThumb(this))

        return if (href.startsWith("/series/")) {
            newTvSeriesSearchResponse(title, fullUrl, TvType.TvSeries) {
                this.posterUrl = poster
            }
        } else {
            newMovieSearchResponse(title, fullUrl, TvType.Documentary) {
                this.posterUrl = poster
            }
        }
    }

    private fun parseH1TitleAndYear(h1: Element?): Pair<String, Int?>? {
        val cloned = h1?.clone() ?: return null
        val smallText = cloned.selectFirst("small")?.text().orEmpty()
        val year = Regex("""\b(19\d{2}|20\d{2})\b""").find(smallText)?.groupValues?.get(1)?.toIntOrNull()
        cloned.select("small").remove()
        val cleanTitle = cloned.text().trim()
        if (cleanTitle.isBlank()) return null
        return cleanTitle to year
    }

    private fun extractCardThumb(el: Element): String? {
        val img = el.selectFirst("img")
        val srcset = img?.attr("srcset").orEmpty()
        val largeFromSrcset = srcset.split(",")
            .map { it.trim().split(Regex("""\s+""")).firstOrNull().orEmpty() }
            .lastOrNull { it.isNotBlank() }
        val raw = largeFromSrcset
            ?: el.attr("data-thumb").ifBlank { null }
            ?: img?.attr("src")?.ifBlank { null }
        return fixUrlNull(raw)
    }

    private fun upgradeThumb(url: String?): String? {
        return url?.replace("/img/thumbs/320/", "/img/thumbs/640/")
    }

    private fun parseDurationMinutes(raw: String): Int? {
        val parts = raw.trim().split(":").mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 60 + parts[1] + if (parts[2] >= 30) 1 else 0
            2 -> parts[0] + if (parts[1] >= 30) 1 else 0
            else -> null
        }?.takeIf { it > 0 }
    }

    private fun parseIsoDurationMinutes(html: String): Int? {
        val m = Regex(""""duration"\s*:\s*"PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?"""").find(html)
            ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: 0
        val min = m.groupValues[2].toIntOrNull() ?: 0
        val sec = m.groupValues[3].toIntOrNull() ?: 0
        val total = h * 60 + min + if (sec >= 30) 1 else 0
        return total.takeIf { it > 0 }
    }

    private fun parseSeasonEpisode(badge: String, fallbackEpisode: Int): Pair<Int, Int> {
        Regex("""S(\d+)E(\d+)""", RegexOption.IGNORE_CASE).find(badge)?.let {
            return (it.groupValues[1].toIntOrNull() ?: 1) to (it.groupValues[2].toIntOrNull() ?: fallbackEpisode)
        }
        Regex("""(?:Part|Ep\.?|Episode)\s*(\d+)""", RegexOption.IGNORE_CASE).find(badge)?.let {
            return 1 to (it.groupValues[1].toIntOrNull() ?: fallbackEpisode)
        }
        Regex("""^(\d+)/\d+$""").find(badge)?.let {
            return 1 to (it.groupValues[1].toIntOrNull() ?: fallbackEpisode)
        }
        return 1 to fallbackEpisode
    }

    companion object {
        private val defaultHeaders = mapOf(
            "User-Agent" to
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Referer" to "https://ihavenotv.com/",
        )
    }
}
