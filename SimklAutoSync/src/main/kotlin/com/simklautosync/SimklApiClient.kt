package com.simklautosync

import android.content.Context
import android.util.Log
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.SimklSyncServices
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.isAnimeBased
import com.lagradost.cloudstream3.isLiveStream
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.AuthToken
import com.lagradost.cloudstream3.syncproviders.SyncRepo
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

data class SimklMediaItem(
    val title: String,
    val year: Int?,
    val isMovie: Boolean,
    val season: Int?,
    val episode: Int,
    val ids: Map<String, Any>,
    val syncKey: String,
    val displayLabel: String
)

enum class SyncOutcome {
    SUCCESS,
    NOT_LOGGED_IN,
    INVALID_PAYLOAD,
    RETRYABLE_ERROR
}

object SimklApiClient {
    private const val TAG = "SimklAutoSyncApi"
    private const val SIMKL_BASE_URL = "https://api.simkl.com"

    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }
    private val negativeTitleCache = Collections.synchronizedSet(HashSet<String>())

    fun clearSessionCaches() {
        negativeTitleCache.clear()
    }

    private fun getSimklRepo(): SyncRepo {
        return AccountManager.syncApis.firstOrNull { it.idPrefix == "simkl" }
            ?: SyncRepo(AccountManager.simklApi)
    }

    fun getAccountDisplayName(): String? {
        return runCatching {
            val repo = getSimklRepo()
            val token = repo.authToken() ?: return@runCatching null
            if (token.accessToken.isNullOrBlank()) return@runCatching null
            repo.authUser()?.name?.takeIf { it.isNotBlank() } ?: "Connected"
        }.getOrNull()
    }

    fun getAuthToken(): AuthToken? {
        return runCatching {
            val token = getSimklRepo().authToken()
            if (token == null || token.accessToken.isNullOrBlank()) null else token
        }.getOrNull()
    }

    fun buildMediaItem(
        loadResponse: LoadResponse?,
        episode: ResultEpisode?,
        extraSyncData: Map<String, String>? = null,
        fallbackTitle: String? = null,
        fallbackYear: Int? = null
    ): SimklMediaItem? {
        val tvType = episode?.tvType ?: loadResponse?.type
        if (tvType != null && (tvType.isLiveStream() || tvType == TvType.NSFW)) {
            return null
        }

        val mergedSync = LinkedHashMap<String, String>()
        loadResponse?.syncData?.let { mergedSync.putAll(it) }
        extraSyncData?.let { mergedSync.putAll(it) }
        if (mergedSync.isEmpty()) return null

        val ids = extractSimklIds(mergedSync)
        if (ids.isEmpty()) return null

        val isMovie = resolveIsMovie(loadResponse, episode, tvType)
        val title = loadResponse?.name?.takeIf { it.isNotBlank() }
            ?: episode?.headerName?.takeIf { it.isNotBlank() }
            ?: fallbackTitle?.takeIf { it.isNotBlank() }
            ?: episode?.name?.takeIf { it.isNotBlank() }
            ?: return null
        val year = loadResponse?.year ?: fallbackYear

        val seasonNum = if (isMovie) null else episode?.season?.takeIf { it > 0 }
        val episodeNum = if (isMovie) {
            0
        } else {
            episode?.episode?.takeIf { it > 0 } ?: return null
        }

        val primaryIdPart = ids.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
        val syncKey = if (isMovie) {
            "movie|$primaryIdPart"
        } else {
            "show|$primaryIdPart|s${seasonNum ?: 0}|e$episodeNum"
        }

        val displayLabel = if (isMovie) {
            if (year != null) "$title ($year)" else title
        } else if (seasonNum != null) {
            "$title S${seasonNum.toString().padStart(2, '0')}E${episodeNum.toString().padStart(2, '0')}"
        } else {
            "$title E${episodeNum.toString().padStart(2, '0')}"
        }

        return SimklMediaItem(
            title = title,
            year = year,
            isMovie = isMovie,
            season = seasonNum,
            episode = episodeNum,
            ids = ids,
            syncKey = syncKey,
            displayLabel = displayLabel
        )
    }

    suspend fun buildMediaItemWithFallback(
        context: Context,
        loadResponse: LoadResponse?,
        episode: ResultEpisode?,
        extraSyncData: Map<String, String>? = null,
        fallbackTitle: String? = null,
        fallbackYear: Int? = null
    ): SimklMediaItem? {
        buildMediaItem(loadResponse, episode, extraSyncData, fallbackTitle, fallbackYear)?.let { return it }

        if (!SimklSyncPrefs.isTitleFallbackEnabled(context)) return null
        val tvType = episode?.tvType ?: loadResponse?.type
        if (tvType != null && (tvType.isLiveStream() || tvType == TvType.NSFW)) return null

        val isMovie = resolveIsMovie(loadResponse, episode, tvType)
        val rawTitle = loadResponse?.name?.takeIf { it.isNotBlank() }
            ?: episode?.headerName?.takeIf { it.isNotBlank() }
            ?: fallbackTitle?.takeIf { it.isNotBlank() }
            ?: episode?.name?.takeIf { it.isNotBlank() }
            ?: return null
        val year = loadResponse?.year ?: fallbackYear

        val seasonNum = if (isMovie) null else episode?.season?.takeIf { it > 0 }
        val episodeNum = if (isMovie) {
            0
        } else {
            episode?.episode?.takeIf { it > 0 } ?: return null
        }

        val resolvedIds = resolveIdsByTitle(context, rawTitle, year, isMovie, tvType)
        if (resolvedIds.isEmpty()) return null

        val primaryIdPart = resolvedIds.entries.sortedBy { it.key }.joinToString(",") { "${it.key}:${it.value}" }
        val syncKey = if (isMovie) {
            "movie|$primaryIdPart"
        } else {
            "show|$primaryIdPart|s${seasonNum ?: 0}|e$episodeNum"
        }
        val displayLabel = if (isMovie) {
            if (year != null) "$rawTitle ($year)" else rawTitle
        } else if (seasonNum != null) {
            "$rawTitle S${seasonNum.toString().padStart(2, '0')}E${episodeNum.toString().padStart(2, '0')}"
        } else {
            "$rawTitle E${episodeNum.toString().padStart(2, '0')}"
        }

        return SimklMediaItem(
            title = rawTitle,
            year = year,
            isMovie = isMovie,
            season = seasonNum,
            episode = episodeNum,
            ids = resolvedIds,
            syncKey = syncKey,
            displayLabel = displayLabel
        )
    }

    private fun cleanSearchTitle(raw: String): String {
        return raw
            .replace(Regex("""(?i)\s*\(?\bSeason\s*\d+\b\)?"""), "")
            .replace(Regex("""(?i)\s*\[[^\]]*]"""), "")
            .replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
    }

    private fun normalizeForMatch(text: String): String {
        return text.lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private suspend fun resolveIdsByTitle(
        context: Context,
        rawTitle: String,
        year: Int?,
        isMovie: Boolean,
        tvType: TvType?
    ): Map<String, Any> {
        val searchTitle = cleanSearchTitle(rawTitle).ifBlank { rawTitle.trim() }
        val cacheKey = "${if (isMovie) "m" else "s"}|${normalizeForMatch(searchTitle)}|${year ?: 0}"

        SimklSyncPrefs.getCachedTitleIds(context, cacheKey)?.let { return it }
        if (negativeTitleCache.contains(cacheKey)) return emptyMap()

        val token = getAuthToken() ?: return emptyMap()
        val headers = buildHeaders(token)
        val encoded = runCatching { URLEncoder.encode(searchTitle, "UTF-8") }.getOrNull() ?: return emptyMap()

        val endpoints = if (isMovie) {
            listOf("movie")
        } else if (tvType == TvType.Anime || tvType == TvType.OVA) {
            listOf("anime", "tv")
        } else {
            listOf("tv")
        }

        val targetNorm = normalizeForMatch(searchTitle)
        var bestIds: Map<String, Any>? = null
        var bestScore = 0

        for (endpoint in endpoints) {
            val url = "$SIMKL_BASE_URL/search/$endpoint?q=$encoded&page=1&limit=10"
            val resp = runCatching {
                app.get(url, headers = headers, timeout = 10L)
            }.getOrNull() ?: continue

            if (!resp.isSuccessful) continue
            val items = runCatching {
                mapper.readValue<List<Map<String, Any?>>>(resp.text)
            }.getOrNull() ?: continue

            for (entry in items) {
                val candTitle = (entry["title"] as? String)?.trim() ?: continue
                val candNorm = normalizeForMatch(cleanSearchTitle(candTitle))
                val candYear = (entry["year"] as? Number)?.toInt()

                var score = when {
                    candNorm == targetNorm -> 70
                    candNorm.startsWith(targetNorm) || targetNorm.startsWith(candNorm) -> 40
                    else -> 0
                }
                if (score == 0) continue

                if (year != null && candYear != null) {
                    val diff = abs(year - candYear)
                    score += when {
                        diff == 0 -> 30
                        diff == 1 -> 20
                        else -> -25
                    }
                } else if (year == null) {
                    score += 10
                }

                @Suppress("UNCHECKED_CAST")
                val rawIds = entry["ids"] as? Map<String, Any?> ?: continue
                val parsedIds = LinkedHashMap<String, Any>()
                (rawIds["simkl_id"] ?: rawIds["simkl"])?.let { v ->
                    when (v) {
                        is Number -> parsedIds["simkl"] = v.toInt()
                        is String -> v.toIntOrNull()?.let { parsedIds["simkl"] = it }
                    }
                }
                (rawIds["imdb"] as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    parsedIds["imdb"] = it
                }
                (rawIds["tmdb"] ?: rawIds["tmdb_id"])?.let { v ->
                    when (v) {
                        is Number -> parsedIds["tmdb"] = v.toInt()
                        is String -> v.toIntOrNull()?.let { parsedIds["tmdb"] = it }
                    }
                }
                (rawIds["mal"] ?: rawIds["mal_id"])?.let { v ->
                    when (v) {
                        is Number -> parsedIds["mal"] = v.toInt()
                        is String -> v.toIntOrNull()?.let { parsedIds["mal"] = it }
                    }
                }
                if (parsedIds.isEmpty()) continue

                if (score > bestScore) {
                    bestScore = score
                    bestIds = parsedIds
                }
            }
            if (bestScore >= 90) break
        }

        if (bestIds != null && bestScore >= 70) {
            SimklSyncPrefs.putCachedTitleIds(context, cacheKey, bestIds)
            Log.i(TAG, "Resolved Simkl IDs via title search ($searchTitle, score=$bestScore): $bestIds")
            return bestIds
        }

        negativeTitleCache.add(cacheKey)
        return emptyMap()
    }

    private fun resolveIsMovie(
        loadResponse: LoadResponse?,
        episode: ResultEpisode?,
        tvType: TvType?
    ): Boolean {
        return when (loadResponse) {
            is MovieLoadResponse -> true
            is TvSeriesLoadResponse, is AnimeLoadResponse -> false
            else -> {
                if (tvType != null) {
                    tvType.isMovieType()
                } else {
                    (episode?.episode ?: 0) <= 0 && episode?.season == null
                }
            }
        }
    }

    fun extractSimklIds(syncData: Map<String, String>): Map<String, Any> {
        val ids = LinkedHashMap<String, Any>()

        val simklRaw = syncData[AccountManager.simklApi.idPrefix]
            ?: syncData[LoadResponse.simklIdPrefix]
            ?: syncData["simkl"]
        if (!simklRaw.isNullOrBlank()) {
            val parsed = runCatching { LoadResponse.readIdFromString(simklRaw) }.getOrNull()
            if (!parsed.isNullOrEmpty()) {
                for ((service, rawVal) in parsed) {
                    val value = rawVal.trim()
                    if (value.isEmpty()) continue
                    when (service) {
                        SimklSyncServices.Simkl -> ids["simkl"] = value.toIntOrNull() ?: value
                        SimklSyncServices.Imdb -> ids["imdb"] = value
                        SimklSyncServices.Tmdb -> ids["tmdb"] = value.toIntOrNull() ?: value
                        SimklSyncServices.Mal -> ids["mal"] = value.toIntOrNull() ?: value
                        SimklSyncServices.AniList -> ids["anilist"] = value.toIntOrNull() ?: value
                    }
                }
            }
        }

        // Fallbacks if provider put MAL/AniList/IMDb/TMDb keys directly in syncData
        if (!ids.containsKey("mal")) {
            syncData[AccountManager.malApi.idPrefix]?.trim()?.takeIf { it.isNotEmpty() }?.let {
                ids["mal"] = it.toIntOrNull() ?: it
            }
        }
        if (!ids.containsKey("anilist")) {
            syncData[AccountManager.aniListApi.idPrefix]?.trim()?.takeIf { it.isNotEmpty() }?.let {
                ids["anilist"] = it.toIntOrNull() ?: it
            }
        }
        if (!ids.containsKey("imdb")) {
            syncData["imdb"]?.trim()?.takeIf { it.isNotEmpty() }?.let { ids["imdb"] = it }
        }
        if (!ids.containsKey("tmdb")) {
            syncData["tmdb"]?.trim()?.takeIf { it.isNotEmpty() }?.let {
                ids["tmdb"] = it.toIntOrNull() ?: it
            }
        }

        return ids
    }

    fun formatUtcIso(timeMs: Long = System.currentTimeMillis()): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(timeMs))
    }

    private fun buildHeaders(token: AuthToken): Map<String, String> {
        return LinkedHashMap(SimklApi.Companion.getHeaders(token)).apply {
            put("Content-Type", "application/json")
            put("Accept", "application/json")
        }
    }

    suspend fun syncHistory(
        context: Context,
        item: SimklMediaItem,
        watchedAtIso: String = formatUtcIso()
    ): SyncOutcome {
        val token = getAuthToken() ?: return SyncOutcome.NOT_LOGGED_IN
        val headers = buildHeaders(token)

        val mediaEntry = LinkedHashMap<String, Any>().apply {
            put("title", item.title)
            item.year?.let { put("year", it) }
            put("ids", item.ids)
            if (item.isMovie) {
                put("watched_at", watchedAtIso)
            } else if (item.season != null && item.season > 0) {
                put(
                    "seasons",
                    listOf(
                        mapOf(
                            "number" to item.season,
                            "episodes" to listOf(
                                mapOf(
                                    "number" to item.episode,
                                    "watched_at" to watchedAtIso
                                )
                            )
                        )
                    )
                )
            } else {
                put(
                    "episodes",
                    listOf(
                        mapOf(
                            "number" to item.episode,
                            "watched_at" to watchedAtIso
                        )
                    )
                )
            }
        }

        val payload = if (item.isMovie) {
            mapOf("movies" to listOf(mediaEntry))
        } else {
            mapOf("shows" to listOf(mediaEntry))
        }

        return try {
            val response = app.post(
                "$SIMKL_BASE_URL/sync/history",
                headers = headers,
                json = payload,
                timeout = 15L
            )
            when {
                response.isSuccessful -> {
                    runCatching { AccountManager.simklApi.requireLibraryRefresh = true }
                    Log.i(TAG, "Synced to Simkl history: ${item.displayLabel} (code=${response.code})")
                    SimklSyncPrefs.markSynced(context, item.syncKey, item.displayLabel, "Synced")
                    SyncOutcome.SUCCESS
                }
                response.code == 401 -> {
                    Log.w(TAG, "Simkl unauthorized (401) for ${item.displayLabel}")
                    SimklSyncPrefs.recordLogOnly(context, item.syncKey, item.displayLabel, "Auth expired (401)")
                    SyncOutcome.NOT_LOGGED_IN
                }
                response.code in 400..499 && response.code != 429 -> {
                    Log.w(TAG, "Simkl rejected payload (${response.code}) for ${item.displayLabel}: ${response.text}")
                    SimklSyncPrefs.recordLogOnly(context, item.syncKey, item.displayLabel, "Rejected (${response.code})")
                    SyncOutcome.INVALID_PAYLOAD
                }
                else -> {
                    Log.w(TAG, "Simkl transient error (${response.code}) for ${item.displayLabel}")
                    SyncOutcome.RETRYABLE_ERROR
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Simkl network error for ${item.displayLabel}: ${t.message}")
            SyncOutcome.RETRYABLE_ERROR
        }
    }

    suspend fun scrobble(
        action: String,
        item: SimklMediaItem,
        progressPercent: Double
    ): Boolean {
        val token = getAuthToken() ?: return false
        val headers = buildHeaders(token)
        val clampedProgress = ((progressPercent.coerceIn(0.0, 100.0) * 10.0).roundToInt() / 10.0)

        val mediaObj = LinkedHashMap<String, Any>().apply {
            put("title", item.title)
            item.year?.let { put("year", it) }
            put("ids", item.ids)
        }

        val payload = if (item.isMovie) {
            mapOf(
                "movie" to mediaObj,
                "progress" to clampedProgress
            )
        } else {
            val episodeObj = LinkedHashMap<String, Any>().apply {
                item.season?.takeIf { it > 0 }?.let { put("season", it) }
                put("episode", item.episode)
            }
            mapOf(
                "show" to mediaObj,
                "episode" to episodeObj,
                "progress" to clampedProgress
            )
        }

        return try {
            val response = app.post(
                "$SIMKL_BASE_URL/scrobble/$action",
                headers = headers,
                json = payload,
                timeout = 10L
            )
            if (response.isSuccessful) {
                Log.d(TAG, "Scrobble $action (${clampedProgress}%): ${item.displayLabel}")
                true
            } else {
                Log.d(TAG, "Scrobble $action failed (${response.code}): ${item.displayLabel}")
                false
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Scrobble $action error: ${t.message}")
            false
        }
    }
}
