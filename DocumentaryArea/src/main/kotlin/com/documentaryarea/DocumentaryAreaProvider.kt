package com.documentaryarea

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

class DocumentaryAreaProvider : MainAPI() {
    override var mainUrl = "https://www.documentaryarea.com"
    override var name = "Documentary Area"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Documentary, TvType.TvSeries)
    override var lang = "en"

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        private val REQUEST_HEADERS = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )

        private val YEAR_REGEX = Regex("""\b((?:19|20)\d{2})\b""")
        private val HD_REGEX = Regex("""\bHD\b""", RegexOption.IGNORE_CASE)
        private val PAGE_PARAM_REGEX = Regex("""[?&]page=(\d+)""")
        private val SEASON_REGEX = Regex("""(?i)\b(?:S|Season\s*)(\d+)\b""")
        private val OBJECT_BLOCK_REGEX = Regex("""\{([^}]+)\}""")
        private val FILE_PROP_REGEX = Regex("""\bfile\s*:\s*["']([^"']+)["']""")
        private val LABEL_PROP_REGEX = Regex("""\blabel\s*:\s*["']([^"']+)["']""")
        private val BR_TAG_REGEX = Regex("""(?i)<br\s*/?>""")
        private const val MAX_SERIES_PAGES = 25
    }

    override val mainPage = mainPageOf(
        "/results.php" to "Featured",
        "/results-recent.php" to "Newly Added",
        "slider:last_watched" to "Last Watched",
        "/results-mostviewed.php" to "Most Viewed",
        "/results-year.php" to "Latest by Year",
        "/series.php" to "Complete Series",
        "/3D.php" to "3D Documentaries",
        "/results.php?genre=History" to "History",
        "/results.php?genre=Science" to "Science",
        "/results.php?genre=Nature" to "Nature",
        "/results.php?genre=Technology" to "Technology",
        "/results.php?genre=Culture" to "Culture",
        "/results.php?genre=Medicine" to "Medicine",
        "/results.php?genre=Art" to "Art",
        "/results.php?genre=Prehistory" to "Prehistory",
        "/results.php?genre=Ancient" to "Ancient History",
        "/results.php?genre=Archaeology" to "Archaeology",
        "/results.php?genre=Biographies" to "Biographies",
        "/results.php?genre=War" to "War",
        "/results.php?genre=Astronomy" to "Astronomy",
        "/results.php?genre=Physics" to "Physics",
        "/results.php?genre=Space" to "Space",
        "/results.php?genre=The+Universe" to "The Universe",
        "/results.php?genre=Wildlife" to "Wildlife",
        "/results.php?genre=Environmentalism" to "Environmentalism",
        "/results.php?genre=Computer+Science" to "Computer Science",
        "/results.php?genre=The+Future" to "The Future",
        "/results.php?genre=The+Brain" to "The Brain",
        "/results.php?genre=Music" to "Music",
        "/results.php?genre=Travel" to "Travel",
        "/results.php?genre=Politics" to "Politics",
        "/results.php?genre=Religions" to "Religions"
    )

    private fun encodeParam(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun decodeParam(value: String): String = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (_: Exception) {
        value
    }

    private fun cleanText(raw: String): String {
        return raw.replace("\u00A0", " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun cleanHtmlParagraph(element: Element?): String? {
        if (element == null) return null
        val withNewlines = BR_TAG_REGEX.replace(element.html(), "\n")
        val parsedText = Jsoup.parse(withNewlines).text()
            .replace("\u00A0", " ")
            .lines()
            .map { it.replace(Regex("""[ \t]{2,}"""), " ").trim() }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
            .trim()
        return parsedText.ifBlank { null }
    }

    private fun resolveUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return mainUrl
        val base = mainUrl.removeSuffix("/")
        val resolved = when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$base$trimmed"
            else -> "$base/$trimmed"
        }
        // Normalize bare documentaryarea.com to www.documentaryarea.com so session cookies match.
        return resolved.replaceFirst(
            Regex("""^https?://documentaryarea\.com(?=/|$)""", RegexOption.IGNORE_CASE),
            base
        )
    }

    private fun extractImageUrl(img: Element?): String? {
        if (img == null) return null
        val src = img.attr("src").trim().ifBlank { img.attr("data-src").trim() }
        return src.takeIf { it.isNotBlank() }?.let(::resolveUrl)
    }

    private fun extractMetaLineText(cardDiv: Element): String {
        val clone = cardDiv.clone()
        clone.select("h1, h2, .comments-space, .imagen, strong, a, script, div[style]").remove()
        return cleanText(clone.text())
    }

    private fun parseQueryParam(url: String, paramName: String): String? {
        return try {
            val query = URI(url).rawQuery ?: return null
            query.split("&").firstNotNullOfOrNull { pair ->
                val eq = pair.indexOf('=')
                if (eq <= 0) return@firstNotNullOfOrNull null
                val key = decodeParam(pair.substring(0, eq))
                if (key == paramName) decodeParam(pair.substring(eq + 1)) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun hasNextPage(doc: Document, currentSitePage: Int): Boolean {
        return doc.select(".blog-pagenat-wthree a[href]").any { anchor ->
            val href = anchor.attr("href")
            val targetPage = PAGE_PARAM_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()
            targetPage != null && targetPage > currentSitePage
        }
    }

    private fun parseSliderCards(doc: Document): List<SearchResponse> {
        val seen = HashSet<String>()
        val items = mutableListOf<SearchResponse>()
        for (card in doc.select(".Latest-tv-series .flexslider .w3l-movie-gride-agile")) {
            val anchor = card.selectFirst("h6 a[href], a[href]") ?: continue
            val href = anchor.attr("href").trim()
            if (href.isBlank()) continue
            val itemUrl = resolveUrl(href)
            if (!seen.add(itemUrl)) continue

            val title = cleanText(
                card.selectFirst("h6 a")?.text()
                    ?: card.selectFirst("img")?.attr("alt")
                    ?: anchor.text()
            )
            if (title.isBlank()) continue

            val poster = extractImageUrl(card.selectFirst("img"))
            items.add(
                newMovieSearchResponse(title, itemUrl, TvType.Documentary) {
                    this.posterUrl = poster
                }
            )
        }
        return items
    }

    private fun parseListingCards(doc: Document): List<SearchResponse> {
        val seen = HashSet<String>()
        val items = mutableListOf<SearchResponse>()

        for (block in doc.select(".col-md-8.wthree-top-news-left .wthree-news-left")) {
            val titleAnchor = block.selectFirst("h1 a[href], h2 a[href]") ?: continue
            val rawHref = titleAnchor.attr("href").trim()
            if (rawHref.isBlank() || rawHref.endsWith("search=")) continue

            val title = cleanText(titleAnchor.text())
            if (title.isBlank()) continue

            val itemUrl = resolveUrl(rawHref)
            if (!seen.add(itemUrl)) continue

            val poster = extractImageUrl(block.selectFirst(".imagen img"))
            val cardDiv = block.selectFirst("article > div") ?: block.selectFirst("div")
            val metaText = cardDiv?.let(::extractMetaLineText).orEmpty()
            val year = YEAR_REGEX.find(metaText)?.groupValues?.get(1)?.toIntOrNull()
            val quality = if (HD_REGEX.containsMatchIn(metaText)) SearchQuality.HD else null

            val isSeries = itemUrl.contains("results-series.php", ignoreCase = true)
            val response = if (isSeries) {
                newTvSeriesSearchResponse(title, itemUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = year
                    this.quality = quality
                }
            } else {
                newMovieSearchResponse(title, itemUrl, TvType.Documentary) {
                    this.posterUrl = poster
                    this.year = year
                    this.quality = quality
                }
            }
            items.add(response)
        }
        return items
    }

    private fun buildPagedUrl(pathOrEndpoint: String, sitePage: Int): String {
        val baseUrl = resolveUrl(pathOrEndpoint)
        if (sitePage <= 0) return baseUrl
        val sep = if (baseUrl.contains("?")) "&" else "?"
        return "$baseUrl${sep}page=$sitePage"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        return try {
            if (request.data == "slider:last_watched") {
                if (page > 1) {
                    return newHomePageResponse(
                        HomePageList(request.name, emptyList(), isHorizontalImages = false),
                        hasNext = false
                    )
                }
                val resp = app.get("$mainUrl/home.php", headers = REQUEST_HEADERS, timeout = 15L)
                if (!resp.isSuccessful) return null
                val doc = Jsoup.parse(resp.text, mainUrl)
                val items = parseSliderCards(doc)
                return newHomePageResponse(
                    HomePageList(request.name, items, isHorizontalImages = false),
                    hasNext = false
                )
            }

            val sitePage = (page - 1).coerceAtLeast(0)
            val targetUrl = buildPagedUrl(request.data, sitePage)
            val resp = app.get(targetUrl, headers = REQUEST_HEADERS, timeout = 15L)
            if (!resp.isSuccessful) return null

            val doc = Jsoup.parse(resp.text, targetUrl)
            val items = parseListingCards(doc)
            newHomePageResponse(
                HomePageList(request.name, items, isHorizontalImages = false),
                hasNext = hasNextPage(doc, sitePage)
            )
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return newSearchResponseList(emptyList(), false)

        val sitePage = (page - 1).coerceAtLeast(0)
        val searchUrl = buildPagedUrl("/results.php?search=${encodeParam(cleanQuery)}", sitePage)

        return try {
            val resp = app.get(searchUrl, headers = REQUEST_HEADERS, timeout = 15L)
            if (!resp.isSuccessful) return newSearchResponseList(emptyList(), false)
            val doc = Jsoup.parse(resp.text, searchUrl)
            val items = parseListingCards(doc)
            newSearchResponseList(items, hasNextPage(doc, sitePage))
        } catch (e: Exception) {
            e.printStackTrace()
            newSearchResponseList(emptyList(), false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse>? = search(query, 1)?.items

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    private data class SeriesEpisodeRaw(
        val title: String,
        val url: String,
        val poster: String?,
        val description: String?,
        val year: Int?,
        val genres: List<String>
    )

    private fun parseSeriesPageEpisodes(doc: Document): List<SeriesEpisodeRaw> {
        val list = mutableListOf<SeriesEpisodeRaw>()
        for (block in doc.select(".col-md-8.wthree-top-news-left .wthree-news-left")) {
            val anchor = block.selectFirst("h1 a[href], h2 a[href]") ?: continue
            val href = anchor.attr("href").trim()
            if (href.isBlank()) continue

            val epTitle = cleanText(anchor.text())
            if (epTitle.isBlank()) continue

            val epUrl = resolveUrl(href)
            val poster = extractImageUrl(block.selectFirst(".imagen img"))
            val desc = cleanHtmlParagraph(block.selectFirst(".comments-space"))
            val cardDiv = block.selectFirst("article > div") ?: block.selectFirst("div")
            val metaText = cardDiv?.let(::extractMetaLineText).orEmpty()
            val year = YEAR_REGEX.find(metaText)?.groupValues?.get(1)?.toIntOrNull()

            // Remaining words in metadata line after removing year and HD/3D are genres
            val genres = metaText
                .replace(YEAR_REGEX, "")
                .replace(Regex("""\b(?:HD|3D)\b""", RegexOption.IGNORE_CASE), "")
                .trim()
                .takeIf { it.isNotBlank() }
                ?.let { listOf(it) }
                ?: emptyList()

            list.add(SeriesEpisodeRaw(epTitle, epUrl, poster, desc, year, genres))
        }
        return list
    }

    private suspend fun loadSeries(targetUrl: String): LoadResponse? {
        val firstResp = app.get(targetUrl, headers = REQUEST_HEADERS, timeout = 15L)
        if (!firstResp.isSuccessful) return null
        val firstDoc = Jsoup.parse(firstResp.text, targetUrl)

        val seriesTitle = cleanText(
            firstDoc.selectFirst(".col-md-8.wthree-top-news-left h1")?.text()
                ?: parseQueryParam(targetUrl, "search")
                ?: "Documentary Series"
        )

        val collected = mutableListOf<SeriesEpisodeRaw>()
        val seenUrls = HashSet<String>()

        fun addUnique(items: List<SeriesEpisodeRaw>) {
            for (item in items) {
                if (seenUrls.add(item.url)) {
                    collected.add(item)
                }
            }
        }

        addUnique(parseSeriesPageEpisodes(firstDoc))

        var currentDoc = firstDoc
        var sitePage = 0
        while (sitePage + 1 < MAX_SERIES_PAGES && hasNextPage(currentDoc, sitePage)) {
            sitePage++
            val nextUrl = buildPagedUrl(targetUrl, sitePage)
            val nextResp = try {
                app.get(nextUrl, headers = REQUEST_HEADERS, timeout = 15L)
            } catch (_: Exception) {
                break
            }
            if (!nextResp.isSuccessful) break
            currentDoc = Jsoup.parse(nextResp.text, nextUrl)
            val pageItems = parseSeriesPageEpisodes(currentDoc)
            if (pageItems.isEmpty()) break
            addUnique(pageItems)
        }

        if (collected.isEmpty()) return null

        val defaultSeason = SEASON_REGEX.find(seriesTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val episodes = collected.mapIndexed { idx, ep ->
            val epSeason = SEASON_REGEX.find(ep.title)?.groupValues?.get(1)?.toIntOrNull() ?: defaultSeason
            newEpisode(ep.url) {
                this.name = ep.title
                this.season = epSeason
                this.episode = idx + 1
                this.posterUrl = ep.poster
                this.description = ep.description
            }
        }

        val firstItem = collected.first()
        val seriesTags = collected.flatMap { it.genres }.distinct().ifEmpty { null }

        return newTvSeriesLoadResponse(seriesTitle, targetUrl, TvType.TvSeries, episodes) {
            this.posterUrl = firstItem.poster
            this.year = firstItem.year
            this.plot = firstItem.description
            this.tags = seriesTags
        }
    }

    private fun parseDurationMinutes(rawDuration: String?): Int? {
        val text = rawDuration?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val parts = text.split(":").mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 60 + parts[1] + if (parts[2] >= 30) 1 else 0
            2 -> parts[0] + if (parts[1] >= 30) 1 else 0
            1 -> parts[0]
            else -> null
        }?.takeIf { it > 0 }
    }

    override suspend fun load(url: String): LoadResponse? {
        val targetUrl = resolveUrl(url)
        return try {
            if (targetUrl.contains("results-series.php", ignoreCase = true)) {
                return loadSeries(targetUrl)
            }

            val resp = app.get(targetUrl, headers = REQUEST_HEADERS, timeout = 15L)
            if (!resp.isSuccessful) return null
            val doc = Jsoup.parse(resp.text, targetUrl)

            val title = cleanText(
                doc.selectFirst(".w3-agile-news-text h1")?.text()
                    ?: doc.selectFirst("meta[itemprop=name]")?.attr("content")
                    ?: parseQueryParam(targetUrl, "title")
                    ?: ""
            )
            if (title.isBlank()) return null

            val poster = extractImageUrl(doc.selectFirst("#imagen img"))
                ?: doc.selectFirst(".s-author meta[itemprop=image]")?.attr("content")?.trim()?.let(::resolveUrl)

            val authorText = cleanText(doc.selectFirst(".s-author p")?.text().orEmpty())
            val year = doc.selectFirst(".s-author meta[itemprop=dateCreated]")?.attr("content")?.trim()?.toIntOrNull()
                ?: YEAR_REGEX.find(authorText)?.groupValues?.get(1)?.toIntOrNull()

            val durationRaw = doc.selectFirst(".s-author time[itemprop=duration]")?.attr("datetime")
            val durationMin = parseDurationMinutes(durationRaw)

            val plot = cleanHtmlParagraph(doc.selectFirst(".w3-agile-news-text .comments"))

            val tags = doc.select(".w3-agile-news-text a[href*=results.php?genre=], .w3-agile-news-text a[href*=results.php?search=]")
                .mapNotNull { cleanText(it.text()).takeIf { t -> t.isNotBlank() } }
                .distinct()
                .take(12)
                .ifEmpty { null }

            val recommendations = mutableListOf<SearchResponse>()
            val seenRecs = HashSet<String>()

            // Link back to the full series if this documentary is part of one
            val seriesLink = doc.selectFirst(".w3-agile-news-text a[href*=results-series.php]")
            val seriesHref = seriesLink?.attr("href")?.trim().orEmpty()
            val seriesName = cleanText(seriesLink?.text().orEmpty())
            if (seriesName.isNotBlank() && seriesHref.isNotBlank() && !seriesHref.endsWith("search=")) {
                val fullSeriesUrl = resolveUrl(seriesHref)
                if (seenRecs.add(fullSeriesUrl)) {
                    recommendations.add(
                        newTvSeriesSearchResponse("Series: $seriesName", fullSeriesUrl, TvType.TvSeries) {
                            this.posterUrl = poster
                        }
                    )
                }
            }

            // Related documentaries from the right-hand carousel
            for (rel in doc.select("#owl-demo .item")) {
                val relAnchor = rel.selectFirst("a[href]") ?: continue
                val relHref = relAnchor.attr("href").trim()
                if (relHref.isBlank()) continue
                val relUrl = resolveUrl(relHref)
                if (!seenRecs.add(relUrl)) continue

                val relTitle = cleanText(
                    rel.selectFirst("h3")?.text()
                        ?: rel.selectFirst("img")?.attr("alt")
                        ?: relAnchor.text()
                )
                if (relTitle.isBlank()) continue

                val relPoster = extractImageUrl(rel.selectFirst("img"))
                recommendations.add(
                    newMovieSearchResponse(relTitle, relUrl, TvType.Documentary) {
                        this.posterUrl = relPoster
                    }
                )
            }

            newMovieLoadResponse(title, targetUrl, TvType.Documentary, targetUrl) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.duration = durationMin
                this.tags = tags
                this.recommendations = recommendations.ifEmpty { null }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun extractArraySection(html: String, key: String): String? {
        val keyRegex = Regex("""\b$key\s*:\s*\[""")
        val match = keyRegex.find(html) ?: return null
        val startBracket = match.range.last
        var depth = 0
        var inQuote: Char? = null
        var escaped = false

        for (i in startBracket until html.length) {
            val ch = html[i]
            if (inQuote != null) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == inQuote) {
                    inQuote = null
                }
            } else {
                when (ch) {
                    '"', '\'' -> inQuote = ch
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) {
                            return html.substring(startBracket + 1, i)
                        }
                    }
                }
            }
        }
        return null
    }

    private data class ParsedVideoSource(
        val priority: Int,
        val displayName: String,
        val url: String,
        val quality: Int
    )

    private fun classifySource(rawUrl: String, rawLabel: String?): ParsedVideoSource {
        val label = rawLabel?.trim().orEmpty()
        return when {
            rawUrl.contains("video3Dfull.php", ignoreCase = true) ||
                label.equals("VR glasses", ignoreCase = true) -> {
                ParsedVideoSource(4, "3D (VR Glasses)", rawUrl, Qualities.P1080.value)
            }
            rawUrl.contains("video3D.php", ignoreCase = true) ||
                label.equals("VR Headsets", ignoreCase = true) -> {
                ParsedVideoSource(3, "3D (VR Headsets)", rawUrl, Qualities.P1080.value)
            }
            rawUrl.contains("videoHD.php", ignoreCase = true) ||
                label.equals("HD", ignoreCase = true) -> {
                ParsedVideoSource(1, "Documentary Area HD", rawUrl, Qualities.P720.value)
            }
            rawUrl.contains("video.php", ignoreCase = true) ||
                label.equals("SD", ignoreCase = true) -> {
                ParsedVideoSource(2, "Documentary Area SD", rawUrl, Qualities.P480.value)
            }
            else -> {
                val q = getQualityFromName(label)
                ParsedVideoSource(5, label.ifBlank { "Documentary Area" }, rawUrl, q)
            }
        }
    }

    private suspend fun fetchPlayerWithFreshSession(targetUrl: String): Triple<String, String, String?>? {
        return withContext(Dispatchers.IO) {
            val capturedCookies = mutableListOf<Cookie>()
            val isolatedCookieJar = object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                    for (cookie in cookies) {
                        capturedCookies.removeAll { it.name == cookie.name && it.domain == cookie.domain }
                        capturedCookies.add(cookie)
                    }
                }

                override fun loadForRequest(url: HttpUrl): List<Cookie> {
                    return capturedCookies.filter { it.matches(url) }
                }
            }

            val client = app.baseClient.newBuilder()
                .cookieJar(isolatedCookieJar)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()

            val request = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
                .header("Referer", "$mainUrl/")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val finalUrl = response.request.url.toString()
                val html = response.body?.string().orEmpty()
                val phpSessId = capturedCookies
                    .lastOrNull { it.name.equals("PHPSESSID", ignoreCase = true) }
                    ?.value
                Triple(finalUrl, html, phpSessId)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val targetUrl = resolveUrl(data)
        val (finalPageUrl, html, phpSessId) = try {
            fetchPlayerWithFreshSession(targetUrl)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        } ?: return false

        if (html.isBlank()) return false

        // Extract and emit subtitles first
        val tracksBlock = extractArraySection(html, "tracks")
        if (tracksBlock != null) {
            val seenSubs = HashSet<String>()
            for (objMatch in OBJECT_BLOCK_REGEX.findAll(tracksBlock)) {
                val obj = objMatch.groupValues[1]
                val fileRaw = FILE_PROP_REGEX.find(obj)?.groupValues?.get(1)?.trim() ?: continue
                if (fileRaw.isBlank()) continue
                val subUrl = resolveUrl(fileRaw)
                if (!seenSubs.add(subUrl)) continue
                val label = LABEL_PROP_REGEX.find(obj)?.groupValues?.get(1)?.trim().orEmpty()
                    .ifBlank { "Subtitles" }
                subtitleCallback(
                    newSubtitleFile(label, subUrl)
                )
            }
        }

        // Extract video sources
        val parsedSources = mutableListOf<ParsedVideoSource>()
        val seenUrls = HashSet<String>()
        val sourcesBlock = extractArraySection(html, "sources")
        if (sourcesBlock != null) {
            for (objMatch in OBJECT_BLOCK_REGEX.findAll(sourcesBlock)) {
                val obj = objMatch.groupValues[1]
                val fileRaw = FILE_PROP_REGEX.find(obj)?.groupValues?.get(1)?.trim() ?: continue
                if (fileRaw.isBlank()) continue
                val videoUrl = resolveUrl(fileRaw)
                if (!seenUrls.add(videoUrl)) continue
                val label = LABEL_PROP_REGEX.find(obj)?.groupValues?.get(1)?.trim()
                parsedSources.add(classifySource(videoUrl, label))
            }
        }

        if (parsedSources.isEmpty()) return false

        val streamHeaders = buildMap {
            put("User-Agent", USER_AGENT)
            put("Referer", finalPageUrl)
            if (!phpSessId.isNullOrBlank()) {
                put("Cookie", "PHPSESSID=$phpSessId")
            }
        }

        for (src in parsedSources.sortedBy { it.priority }) {
            callback(
                newExtractorLink(
                    source = this.name,
                    name = src.displayName,
                    url = src.url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.quality = src.quality
                    this.referer = finalPageUrl
                    this.headers = streamHeaders
                }
            )
        }

        return true
    }
}
