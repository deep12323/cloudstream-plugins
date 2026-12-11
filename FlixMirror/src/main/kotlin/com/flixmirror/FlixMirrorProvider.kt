package com.flixmirror

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections

class FlixMirrorProvider : MainAPI() {
    override var mainUrl = "https://flixmirror.jiostar.work"
    override var name = "FlixMirror"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private val apiHeaders
        get() = mapOf(
            "User-Agent" to PlayDriveExtractor.USER_AGENT,
            "Accept" to "application/json",
            "Referer" to "$mainUrl/"
        )

    private val itemCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, FlixItem>(512, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FlixItem>?): Boolean {
                return size > 500
            }
        }
    )

    override val mainPage = mainPageOf(
        "home:trending" to "Trending Now",
        "cat:latest" to "Latest Releases",
        "cat:all" to "All Movies & Series",
        "cat:bollywood" to "Bollywood",
        "cat:hollywood" to "Hollywood",
        "cat:south" to "South Indian",
        "cat:korean" to "Korean & K-Dramas",
        "cat:series" to "Web Series",
        "platform:Netflix" to "Netflix",
        "platform:Prime Video" to "Amazon Prime Video",
        "platform:Disney+ Hotstar" to "JioHotstar",
        "platform:SonyLIV" to "SonyLIV"
    )

    private fun encodeParam(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun buildItemUrl(item: FlixItem): String {
        val params = buildList {
            item.title?.takeIf { it.isNotBlank() }?.let { add("title=${encodeParam(it)}") }
            item.type?.takeIf { it.isNotBlank() }?.let { add("type=${encodeParam(it)}") }
            item.imdb_id?.takeIf { it.isNotBlank() }?.let { add("imdb=${encodeParam(it)}") }
            item.embed_url?.takeIf { it.isNotBlank() }?.let { add("ref=${encodeParam(it)}") }
        }
        val url = "$mainUrl/item?${params.joinToString("&")}"
        itemCache[url] = item
        return url
    }

    private fun parseQueryParams(url: String): Map<String, String> {
        return try {
            val query = URI(url).rawQuery ?: return emptyMap()
            query.split("&").mapNotNull { pair ->
                val eqIdx = pair.indexOf('=')
                if (eqIdx <= 0) return@mapNotNull null
                val k = URLDecoder.decode(pair.substring(0, eqIdx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eqIdx + 1), "UTF-8")
                k to v
            }.toMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun mapSearchQuality(quality: String?): SearchQuality? {
        val q = quality?.trim()?.lowercase() ?: return null
        return when {
            q.contains("4k") || q.contains("2160") -> SearchQuality.UHD
            q.contains("1080") || q.contains("720") || q.contains("hd") -> SearchQuality.HD
            q.contains("cam") -> SearchQuality.Cam
            else -> null
        }
    }

    private fun FlixItem.toSearchResponse(): SearchResponse? {
        val itemTitle = this.title?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val isSeries = this.type.equals("series", ignoreCase = true)
        val itemUrl = buildItemUrl(this)
        val imgUrl = this.poster?.takeIf { it.isNotBlank() } ?: this.backdrop

        return if (isSeries) {
            newTvSeriesSearchResponse(itemTitle, itemUrl, TvType.TvSeries) {
                this.posterUrl = imgUrl
                this.year = this@toSearchResponse.year?.trim()?.toIntOrNull()
                this.quality = mapSearchQuality(this@toSearchResponse.quality)
            }
        } else {
            newMovieSearchResponse(itemTitle, itemUrl, TvType.Movie) {
                this.posterUrl = imgUrl
                this.year = this@toSearchResponse.year?.trim()?.toIntOrNull()
                this.quality = mapSearchQuality(this@toSearchResponse.quality)
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        return try {
            val dataKey = request.data
            if (dataKey == "home:trending") {
                if (page > 1) {
                    return newHomePageResponse(
                        HomePageList(request.name, emptyList(), isHorizontalImages = false),
                        hasNext = false
                    )
                }
                val resp = PlayDriveExtractor.retryGet("$mainUrl/api/v1/home", headers = apiHeaders)
                    ?: return null
                if (!resp.isSuccessful) return null
                val home: HomeResponse = mapper.readValue(resp.text)
                val items = (home.trending + home.hero_slides)
                    .distinctBy { "${it.imdb_id.orEmpty()}|${it.title.orEmpty()}" }
                    .mapNotNull { it.toSearchResponse() }
                return newHomePageResponse(
                    HomePageList(request.name, items, isHorizontalImages = false),
                    hasNext = false
                )
            }

            val requestUrl = when {
                dataKey.startsWith("cat:") -> {
                    val cat = dataKey.removePrefix("cat:")
                    "$mainUrl/api/v1/catalog?cat=${encodeParam(cat)}&page=$page&limit=24"
                }
                dataKey.startsWith("platform:") -> {
                    val platform = dataKey.removePrefix("platform:")
                    "$mainUrl/api/v1/catalog?cat=all&platform=${encodeParam(platform)}&page=$page&limit=24"
                }
                else -> return null
            }

            val resp = PlayDriveExtractor.retryGet(requestUrl, headers = apiHeaders) ?: return null
            if (!resp.isSuccessful) return null

            val catalog: CatalogResponse = mapper.readValue(resp.text)
            val items = catalog.items.mapNotNull { it.toSearchResponse() }
            val hasNext = catalog.has_next || catalog.page < catalog.pages

            newHomePageResponse(
                HomePageList(request.name, items, isHorizontalImages = false),
                hasNext = hasNext
            )
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return newSearchResponseList(emptyList(), false)
        return try {
            val searchUrl = "$mainUrl/api/v1/search?q=${encodeParam(cleanQuery)}&page=$page&limit=24"
            val resp = PlayDriveExtractor.retryGet(searchUrl, headers = apiHeaders)
                ?: return newSearchResponseList(emptyList(), false)
            if (!resp.isSuccessful) return newSearchResponseList(emptyList(), false)

            val searchResp: FlixSearchResponse = mapper.readValue(resp.text)
            val items = searchResp.results.mapNotNull { it.toSearchResponse() }
            val hasNext = searchResp.has_next || searchResp.page < searchResp.pages
            newSearchResponseList(items, hasNext)
        } catch (e: Exception) {
            e.printStackTrace()
            newSearchResponseList(emptyList(), false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse>? = search(query, 1)?.items

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    private fun parseDurationMinutes(runtime: String?): Int? {
        if (runtime.isNullOrBlank()) return null
        return Regex("""(\d+)""").find(runtime)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun expandLangCodes(langs: List<String>?): List<String> {
        if (langs.isNullOrEmpty()) return emptyList()
        return langs.mapNotNull { code ->
            when (code.trim().uppercase()) {
                "HI" -> "Hindi"
                "EN" -> "English"
                "TA" -> "Tamil"
                "TE" -> "Telugu"
                "ML" -> "Malayalam"
                "KN" -> "Kannada"
                "KO" -> "Korean"
                "JA" -> "Japanese"
                "PA" -> "Punjabi"
                "BN" -> "Bengali"
                "MR" -> "Marathi"
                "ES" -> "Spanish"
                "FR" -> "French"
                "DE" -> "German"
                else -> code.trim().takeIf { it.isNotBlank() }
            }
        }.distinct()
    }

    private fun buildStreamQueryUrl(
        embedUrl: String?,
        imdbId: String?,
        mediaType: String,
        seasonNum: Int? = null,
        epNum: Int? = null
    ): String? {
        val params = buildList {
            embedUrl?.takeIf { it.isNotBlank() }?.let { add("url=${encodeParam(it)}") }
            imdbId?.takeIf { it.isNotBlank() }?.let {
                add("imdb=${encodeParam(it)}")
                add("type=${encodeParam(mediaType)}")
            }
            if (seasonNum != null) add("season=$seasonNum")
            if (epNum != null) add("ep=$epNum")
        }
        if (params.isEmpty()) return null
        return "$mainUrl/api/v1/stream?${params.joinToString("&")}"
    }

    private suspend fun fetchStreamMetadata(
        embedUrl: String?,
        imdbId: String?,
        mediaType: String,
        seasonNum: Int? = null,
        epNum: Int? = null
    ): StreamResponse? {
        val streamQueryUrl = buildStreamQueryUrl(embedUrl, imdbId, mediaType, seasonNum, epNum) ?: return null
        val resp = PlayDriveExtractor.retryGet(streamQueryUrl, headers = apiHeaders) ?: return null
        if (!resp.isSuccessful) return null
        return try {
            val parsed = mapper.readValue<StreamResponse>(resp.text)
            if (parsed.ok) parsed else null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun resolveSlugItem(url: String): FlixItem? {
        val params = parseQueryParams(url)
        val slug = params["watch"]?.takeIf { it.isNotBlank() } ?: run {
            val path = try {
                URI(url).path.orEmpty().trimEnd('/')
            } catch (_: Exception) {
                ""
            }
            when {
                path.startsWith("/movie/") -> path.removePrefix("/movie/")
                path.startsWith("/series/") -> path.removePrefix("/series/")
                else -> null
            }
        }
        if (slug.isNullOrBlank()) return null

        val resp = PlayDriveExtractor.retryGet("$mainUrl/api/v1/item?slug=${encodeParam(slug)}", headers = apiHeaders)
            ?: return null
        if (!resp.isSuccessful) return null
        return try {
            mapper.readValue<ItemSlugResponse>(resp.text).takeIf { it.ok }?.item
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            var cachedItem = itemCache[url] ?: resolveSlugItem(url)
            val queryParams = parseQueryParams(url)

            var title = cachedItem?.title ?: queryParams["title"]
            var imdbId = cachedItem?.imdb_id ?: queryParams["imdb"]
            var rawType = cachedItem?.type ?: queryParams["type"] ?: "Movie"
            var embedUrl = cachedItem?.embed_url ?: queryParams["ref"]

            // If user restored a bookmark with missing fields, look up via search API.
            if (cachedItem == null && !title.isNullOrBlank()) {
                val sUrl = "$mainUrl/api/v1/search?q=${encodeParam(title)}&page=1&limit=10"
                val sResp = PlayDriveExtractor.retryGet(sUrl, headers = apiHeaders)
                if (sResp != null && sResp.isSuccessful) {
                    val found = try {
                        mapper.readValue<FlixSearchResponse>(sResp.text).results.firstOrNull { cand ->
                            (!imdbId.isNullOrBlank() && cand.imdb_id.equals(imdbId, ignoreCase = true)) ||
                                cand.title.equals(title, ignoreCase = true)
                        }
                    } catch (_: Exception) {
                        null
                    }
                    if (found != null) {
                        cachedItem = found
                        title = found.title ?: title
                        imdbId = found.imdb_id ?: imdbId
                        rawType = found.type ?: rawType
                        embedUrl = found.embed_url ?: embedUrl
                    }
                }
            }

            val finalTitle = title?.trim()?.takeIf { it.isNotBlank() } ?: return null
            val mediaTypeGuess = if (rawType.equals("series", ignoreCase = true)) "series" else "movie"

            coroutineScope {
                val detailsDeferred = async {
                    val dParams = buildList {
                        add("title=${encodeParam(finalTitle)}")
                        imdbId?.takeIf { it.isNotBlank() }?.let { add("imdb_id=${encodeParam(it)}") }
                        add("type=${encodeParam(rawType)}")
                    }
                    val dResp = PlayDriveExtractor.retryGet(
                        "$mainUrl/api/v1/details?${dParams.joinToString("&")}",
                        headers = apiHeaders
                    )
                    if (dResp != null && dResp.isSuccessful) {
                        try {
                            mapper.readValue<DetailsResponse>(dResp.text).takeIf { it.ok }
                        } catch (_: Exception) {
                            null
                        }
                    } else null
                }

                val seriesStreamDeferred = async {
                    if (mediaTypeGuess == "series") {
                        fetchStreamMetadata(embedUrl, imdbId, "series")
                    } else null
                }

                val details = detailsDeferred.await()
                val isSeries = mediaTypeGuess == "series" ||
                    details?.type.equals("series", ignoreCase = true) ||
                    (details?.totalSeasons ?: 0) > 0

                val streamData = seriesStreamDeferred.await() ?: if (isSeries) {
                    fetchStreamMetadata(embedUrl, imdbId, "series")
                } else null

                val poster = cachedItem?.poster?.takeIf { it.isNotBlank() }
                    ?: details?.poster?.takeIf { it.isNotBlank() }
                val backdrop = details?.backdrop?.takeIf { it.isNotBlank() }
                    ?: cachedItem?.backdrop?.takeIf { it.isNotBlank() }
                val year = (details?.year ?: cachedItem?.year)?.trim()?.toIntOrNull()
                val rating = (details?.imdb_rating ?: cachedItem?.rating)?.trim()?.toDoubleOrNull()
                val durationMin = parseDurationMinutes(details?.runtime)
                val genres = details?.genres?.takeIf { it.isNotEmpty() } ?: cachedItem?.genres
                val castActors = details?.cast?.mapNotNull { actorName ->
                    actorName.trim().takeIf { it.isNotBlank() }?.let { ActorData(Actor(it, null)) }
                }

                val audioNames = expandLangCodes(cachedItem?.langs)
                val metaHeader = buildList {
                    if (audioNames.isNotEmpty()) add("🔊 Audio: ${audioNames.joinToString(", ")}")
                    cachedItem?.ott_network?.takeIf { it.isNotBlank() }?.let { add("📺 $it") }
                    details?.director?.takeIf { it.isNotBlank() }?.let { add("🎬 Dir: $it") }
                }.joinToString("  •  ")

                val rawSynopsis = details?.synopsis?.takeIf { it.isNotBlank() }
                    ?: cachedItem?.synopsis?.takeIf { it.isNotBlank() }
                    ?: ""
                val fullPlot = when {
                    metaHeader.isNotBlank() && rawSynopsis.isNotBlank() -> "$metaHeader\n\n$rawSynopsis"
                    metaHeader.isNotBlank() -> metaHeader
                    else -> rawSynopsis.ifBlank { null }
                }

                val tags = buildList {
                    genres?.forEach { add(it) }
                    if (audioNames.isNotEmpty()) add("Audio: ${audioNames.joinToString(", ")}")
                    cachedItem?.ott_network?.takeIf { it.isNotBlank() }?.let { add(it) }
                }.distinct().ifEmpty { null }

                val finalImdbId = details?.imdb_id?.trim()?.takeIf { it.isNotBlank() }
                    ?: imdbId?.trim()?.takeIf { it.isNotBlank() }
                imdbId = finalImdbId

                if (isSeries) {
                    val episodes = mutableListOf<Episode>()
                    if (streamData != null && streamData.seasons.isNotEmpty()) {
                        for ((sIdx, season) in streamData.seasons.withIndex()) {
                            val seasonNum = season.season_number?.trim()?.toIntOrNull() ?: (sIdx + 1)
                            for (ep in season.episodes) {
                                val epPayload = mapper.writeValueAsString(
                                    FlixLinkPayload(
                                        embedUrl = embedUrl,
                                        imdbId = imdbId,
                                        mediaType = "series",
                                        seasonNum = seasonNum,
                                        epNum = ep.number,
                                        directProxyUrl = ep.proxy_url,
                                        directStreamUrl = ep.stream_url,
                                        qualities = ep.qualities,
                                        languages = ep.languages
                                    )
                                )
                                episodes.add(
                                    newEpisode(epPayload) {
                                        this.name = ep.title?.takeIf { it.isNotBlank() } ?: "Episode ${ep.number}"
                                        this.season = seasonNum
                                        this.episode = ep.number
                                        this.posterUrl = ep.still?.takeIf { it.isNotBlank() } ?: backdrop ?: poster
                                        this.description = ep.overview?.takeIf { it.isNotBlank() }
                                        this.runTime = ep.runtime?.takeIf { it > 0 }
                                    }
                                )
                            }
                        }
                    }

                    // Fallback single-episode entry if series stream metadata had no episode list yet.
                    if (episodes.isEmpty()) {
                        val fallbackPayload = mapper.writeValueAsString(
                            FlixLinkPayload(
                                embedUrl = embedUrl,
                                imdbId = imdbId,
                                mediaType = "series",
                                seasonNum = 1,
                                epNum = 1
                            )
                        )
                        episodes.add(
                            newEpisode(fallbackPayload) {
                                this.name = "Episode 1"
                                this.season = 1
                                this.episode = 1
                                this.posterUrl = backdrop ?: poster
                            }
                        )
                    }

                    newTvSeriesLoadResponse(finalTitle, url, TvType.TvSeries, episodes) {
                        this.posterUrl = poster ?: backdrop
                        this.backgroundPosterUrl = backdrop ?: poster
                        this.year = year
                        this.plot = fullPlot
                        this.tags = tags
                        this.actors = castActors?.ifEmpty { null }
                        if (rating != null) this.score = Score.from10(rating)
                        if (durationMin != null) this.duration = durationMin
                        finalImdbId?.let { addImdbId(it) }
                    }
                } else {
                    val moviePayload = mapper.writeValueAsString(
                        FlixLinkPayload(
                            embedUrl = embedUrl,
                            imdbId = finalImdbId,
                            mediaType = "movie"
                        )
                    )
                    newMovieLoadResponse(finalTitle, url, TvType.Movie, moviePayload) {
                        this.posterUrl = poster ?: backdrop
                        this.backgroundPosterUrl = backdrop ?: poster
                        this.year = year
                        this.plot = fullPlot
                        this.tags = tags
                        this.actors = castActors?.ifEmpty { null }
                        if (rating != null) this.score = Score.from10(rating)
                        if (durationMin != null) this.duration = durationMin
                        finalImdbId?.let { addImdbId(it) }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun normalizeFlixUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return when {
            trimmed.startsWith("ref:") -> "$mainUrl/api/v1/proxy/embed?t=${encodeParam(trimmed.removePrefix("ref:"))}"
            trimmed.startsWith("fmt1_") -> "$mainUrl/api/v1/proxy/embed?t=${encodeParam(trimmed)}"
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$mainUrl$trimmed"
            else -> "$mainUrl/$trimmed"
        }
    }

    private suspend fun resolveSingleTarget(
        targetUrl: String,
        serverLabel: String?,
        payload: FlixLinkPayload,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seenUrls: MutableSet<String>
    ): Boolean {
        val normalized = normalizeFlixUrl(targetUrl) ?: return false

        // Direct HLS proxy returned by FlixMirror API
        if (normalized.contains("/proxy/hls", ignoreCase = true) ||
            normalized.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        ) {
            if (!seenUrls.add(normalized)) return false
            val maxQ = PlayDriveExtractor.resolveMaxQuality(payload.qualities)
            val langStr = PlayDriveExtractor.formatLanguageNames(payload.languages)
            val linkName = listOfNotNull(serverLabel ?: "FlixMirror Direct", langStr)
                .joinToString(" • ")

            PlayDriveExtractor.emitHlsLink(
                source = name,
                name = linkName,
                url = normalized,
                refererOrigin = mainUrl,
                quality = maxQ,
                callback = callback,
                includeOriginHeader = false
            )
            return true
        }

        return PlayDriveExtractor.resolveEmbedUrl(
            url = normalized,
            referer = "$mainUrl/",
            serverLabel = serverLabel,
            subtitleCallback = subtitleCallback,
            callback = callback,
            seenUrls = seenUrls
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = try {
            mapper.readValue<FlixLinkPayload>(data)
        } catch (_: Exception) {
            return false
        }

        val seenUrls = Collections.synchronizedSet(mutableSetOf<String>())
        var anyResolved = false

        // 1. Try episode-specific direct URLs first if available.
        val directCandidates = listOfNotNull(
            payload.directProxyUrl?.takeIf { it.isNotBlank() },
            payload.directStreamUrl?.takeIf { it.isNotBlank() }
        ).distinct()

        for (candidate in directCandidates) {
            if (resolveSingleTarget(candidate, "FlixMirror", payload, subtitleCallback, callback, seenUrls)) {
                anyResolved = true
            }
        }

        // 2. Query /api/v1/stream for full server list (primary for movies, backup/extra servers for series).
        if (!anyResolved || payload.mediaType == "movie") {
            val streamResp = fetchStreamMetadata(
                embedUrl = payload.embedUrl,
                imdbId = payload.imdbId,
                mediaType = payload.mediaType,
                seasonNum = payload.seasonNum,
                epNum = payload.epNum
            )

            if (streamResp != null) {
                val targets = linkedMapOf<String, String>()

                if (streamResp.type.equals("hls", ignoreCase = true) && !streamResp.proxy_url.isNullOrBlank()) {
                    targets[streamResp.proxy_url] = "FlixMirror Primary"
                }

                for (srv in streamResp.servers) {
                    val srvUrl = srv.url?.takeIf { it.isNotBlank() } ?: continue
                    targets.putIfAbsent(srvUrl, srv.name?.takeIf { it.isNotBlank() } ?: "FlixMirror")
                }

                // For series episodes, check if the refreshed stream metadata has an updated episode URL.
                if (payload.mediaType == "series" && payload.epNum != null) {
                    val matchingEp = streamResp.seasons
                        .firstOrNull { payload.seasonNum == null || it.season_number?.toIntOrNull() == payload.seasonNum }
                        ?.episodes
                        ?.firstOrNull { it.number == payload.epNum }
                    matchingEp?.proxy_url?.takeIf { it.isNotBlank() }?.let {
                        targets.putIfAbsent(it, "FlixMirror Episode")
                    }
                    matchingEp?.stream_url?.takeIf { it.isNotBlank() }?.let {
                        targets.putIfAbsent(it, "FlixMirror Episode")
                    }
                }

                streamResp.proxy_url?.takeIf { it.isNotBlank() }?.let {
                    targets.putIfAbsent(it, "FlixMirror")
                }
                streamResp.stream_url?.takeIf { it.isNotBlank() }?.let {
                    targets.putIfAbsent(it, "FlixMirror")
                }

                val results = coroutineScope {
                    targets.entries.map { (targetUrl, label) ->
                        async {
                            resolveSingleTarget(targetUrl, label, payload, subtitleCallback, callback, seenUrls)
                        }
                    }.awaitAll()
                }
                if (results.any { it }) anyResolved = true
            }
        }

        // 3. Final fallback: resolve item embed_url directly if still nothing resolved.
        if (!anyResolved && !payload.embedUrl.isNullOrBlank()) {
            if (resolveSingleTarget(payload.embedUrl, "FlixMirror Fallback", payload, subtitleCallback, callback, seenUrls)) {
                anyResolved = true
            }
        }

        return anyResolved
    }
}
