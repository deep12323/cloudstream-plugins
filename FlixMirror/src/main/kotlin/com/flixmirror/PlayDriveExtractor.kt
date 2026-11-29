package com.flixmirror

import android.util.Base64
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.delay
import java.net.URI

/**
 * Extracts sealed HLS streams from PlayDrive (`playdrive.vip`) embed pages.
 */
open class PlayDriveExtractor : ExtractorApi() {
    override val name = "PlayDrive"
    override val mainUrl = "https://playdrive.vip"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        resolveEmbedUrl(
            url = url,
            referer = referer,
            serverLabel = null,
            subtitleCallback = subtitleCallback,
            callback = callback
        )
    }

    companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        private const val DEFAULT_SEAL_KEY = "pa4u-stream-seal-v1"
        private val SEAL_KEY_REGEX = Regex("""window\.__PA_SEAL_KEY__\s*=\s*["']([^"']+)["']""")
        private val DIRECT_MEDIA_REGEX = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)

        private val mapper = jacksonObjectMapper().apply {
            configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
        }

        suspend fun retryGet(
            url: String,
            headers: Map<String, String> = mapOf("User-Agent" to USER_AGENT),
            timeout: Long = 20L,
            retries: Int = 2
        ): NiceResponse? {
            var lastResponse: NiceResponse? = null
            for (attempt in 0..retries) {
                try {
                    val resp = app.get(url, headers = headers, timeout = timeout)
                    lastResponse = resp
                    if (resp.isSuccessful || resp.code in 400..499) return resp
                } catch (_: Exception) {
                }
                if (attempt < retries) delay(350L * (attempt + 1))
            }
            return lastResponse
        }

        /**
         * Decodes `pa!~...` URL-safe base64 XOR-sealed strings used by PlayDrive.
         */
        fun unseal(rawValue: String?, sealKey: String = DEFAULT_SEAL_KEY): String {
            val value = rawValue?.trim().orEmpty()
            if (!value.startsWith("pa!~")) return value
            val payload = value.removePrefix("pa!~")
                .replace('-', '+')
                .replace('_', '/')
            val padLen = (4 - (payload.length % 4)) % 4
            val padded = payload + "=".repeat(padLen)
            return try {
                val decoded = Base64.decode(padded, Base64.DEFAULT)
                val keyBytes = sealKey.toByteArray(Charsets.UTF_8)
                if (keyBytes.isEmpty()) return value
                val out = ByteArray(decoded.size)
                for (i in decoded.indices) {
                    out[i] = (decoded[i].toInt() xor keyBytes[i % keyBytes.size].toInt()).toByte()
                }
                String(out, Charsets.UTF_8)
            } catch (_: Exception) {
                value
            }
        }

        /**
         * Walks braces from [marker] while respecting JSON string literals and escapes.
         */
        private fun extractJsonObject(html: String, marker: String): String? {
            val markerIdx = html.indexOf(marker)
            if (markerIdx < 0) return null
            val startIdx = html.indexOf('{', markerIdx)
            if (startIdx < 0) return null

            var depth = 0
            var inString = false
            var escaped = false
            for (i in startIdx until html.length) {
                val ch = html[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                return html.substring(startIdx, i + 1)
                            }
                        }
                    }
                }
            }
            return null
        }

        fun getOrigin(url: String): String? {
            return try {
                val uri = URI(url)
                val scheme = uri.scheme ?: return null
                val host = uri.host ?: return null
                if (uri.port > 0) "$scheme://$host:${uri.port}" else "$scheme://$host"
            } catch (_: Exception) {
                null
            }
        }

        fun resolveRelativeUrl(baseOrigin: String, maybeRelative: String): String {
            val trimmed = maybeRelative.trim()
            return when {
                trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                trimmed.startsWith("//") -> "https:$trimmed"
                trimmed.startsWith("/") -> "$baseOrigin$trimmed"
                else -> "$baseOrigin/$trimmed"
            }
        }

        fun heightToQualityInt(height: Int?): Int {
            return when {
                height == null -> Qualities.Unknown.value
                height >= 2160 -> Qualities.P2160.value
                height >= 1440 -> Qualities.P1440.value
                height >= 1080 -> Qualities.P1080.value
                height >= 720 -> Qualities.P720.value
                height >= 480 -> Qualities.P480.value
                height >= 360 -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
        }

        fun parseQualityInt(label: String?): Int {
            if (label.isNullOrBlank()) return Qualities.Unknown.value
            val s = label.lowercase()
            return when {
                s.contains("2160") || s.contains("4k") -> Qualities.P2160.value
                s.contains("1440") -> Qualities.P1440.value
                s.contains("1080") -> Qualities.P1080.value
                s.contains("720") -> Qualities.P720.value
                s.contains("480") -> Qualities.P480.value
                s.contains("360") -> Qualities.P360.value
                else -> Qualities.Unknown.value
            }
        }

        fun resolveMaxQuality(qualities: List<QualityInfo>?, defaultQuality: Int = Qualities.P1080.value): Int {
            return qualities
                ?.mapNotNull { q ->
                    q.height?.takeIf { it > 0 }?.let { heightToQualityInt(it) }
                        ?: parseQualityInt(q.label ?: q.slug).takeIf { it != Qualities.Unknown.value }
                }
                ?.maxOrNull()
                ?: defaultQuality
        }

        fun formatLanguageNames(languages: List<LangInfo>?): String? {
            return languages
                ?.mapNotNull { it.name?.trim()?.takeIf { n -> n.isNotBlank() } }
                ?.distinct()
                ?.joinToString(", ")
                ?.takeIf { it.isNotBlank() }
        }

        suspend fun emitHlsLink(
            source: String,
            name: String,
            url: String,
            refererOrigin: String,
            quality: Int,
            callback: (ExtractorLink) -> Unit,
            includeOriginHeader: Boolean = true
        ) {
            val cleanOrigin = refererOrigin.trimEnd('/')
            val hdrs = buildMap {
                put("User-Agent", USER_AGENT)
                put("Referer", "$cleanOrigin/")
                if (includeOriginHeader) put("Origin", cleanOrigin)
            }
            callback(
                newExtractorLink(
                    source = source,
                    name = name,
                    url = url,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$cleanOrigin/"
                    this.quality = quality
                    this.headers = hdrs
                }
            )
        }

        suspend fun resolveEmbedUrl(
            url: String,
            referer: String?,
            serverLabel: String?,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit,
            seenUrls: MutableSet<String> = mutableSetOf()
        ): Boolean {
            val headers = mutableMapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
            )
            if (!referer.isNullOrBlank()) {
                headers["Referer"] = referer
            }

            val resp = retryGet(url, headers = headers, timeout = 20L) ?: return false
            if (!resp.isSuccessful) return false

            val finalUrl = resp.okhttpResponse.request.url.toString()
            val embedOrigin = getOrigin(finalUrl) ?: "https://playdrive.vip"
            val html = resp.text

            val playJson = extractJsonObject(html, "window.__PA_PLAY__")
            if (playJson != null) {
                val sealKey = SEAL_KEY_REGEX.find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_SEAL_KEY
                val playData = try {
                    mapper.readValue<PlayDrivePlayData>(playJson)
                } catch (_: Exception) {
                    null
                }

                if (playData != null) {
                    var emitted = false
                    val streamEntries = playData.streams.filter { !it.m3u8_url.isNullOrBlank() }

                    if (streamEntries.isNotEmpty()) {
                        for ((idx, stream) in streamEntries.withIndex()) {
                            val unsealed = unseal(stream.m3u8_url, sealKey)
                            if (unsealed.isBlank()) continue
                            val m3u8Url = resolveRelativeUrl(embedOrigin, unsealed)
                            if (!seenUrls.add(m3u8Url)) continue

                            val maxQuality = resolveMaxQuality(stream.qualities)
                            val langStr = formatLanguageNames(stream.languages)
                            val variantTag = stream.label?.takeIf { it.isNotBlank() }
                                ?: stream.print_name?.takeIf { it.isNotBlank() }
                                ?: if (stream.has_imax) "IMAX" else null

                            val parts = buildList {
                                add(serverLabel?.takeIf { it.isNotBlank() } ?: "FlixMirror")
                                if (variantTag != null) add(variantTag)
                                else if (streamEntries.size > 1) add("Stream ${idx + 1}")
                                if (langStr != null) add(langStr)
                            }

                            emitHlsLink(
                                source = "FlixMirror",
                                name = parts.joinToString(" • "),
                                url = m3u8Url,
                                refererOrigin = embedOrigin,
                                quality = maxQuality,
                                callback = callback
                            )
                            emitted = true
                        }
                    } else {
                        val fallbackRaw = playData.item?.video_url
                        val unsealed = unseal(fallbackRaw, sealKey)
                        if (unsealed.isNotBlank()) {
                            val m3u8Url = resolveRelativeUrl(embedOrigin, unsealed)
                            if (seenUrls.add(m3u8Url)) {
                                val maxQuality = resolveMaxQuality(playData.item?.qualities)
                                val langStr = formatLanguageNames(playData.item?.languages)
                                val linkName = listOfNotNull(
                                    serverLabel?.takeIf { it.isNotBlank() } ?: "FlixMirror",
                                    langStr
                                ).joinToString(" • ")

                                emitHlsLink(
                                    source = "FlixMirror",
                                    name = linkName,
                                    url = m3u8Url,
                                    refererOrigin = embedOrigin,
                                    quality = maxQuality,
                                    callback = callback
                                )
                                emitted = true
                            }
                        }
                    }
                    if (emitted) return true
                }
            }

            // Fallback: check direct .m3u8 / .mp4 URLs embedded in HTML, or delegate to CloudStream extractors.
            var foundFallback = false
            for (match in DIRECT_MEDIA_REGEX.findAll(html)) {
                val mediaUrl = match.value
                if (!seenUrls.add(mediaUrl)) continue
                val linkType = if (mediaUrl.contains(".m3u8", ignoreCase = true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }
                callback(
                    newExtractorLink(
                        source = "FlixMirror",
                        name = serverLabel ?: "FlixMirror Direct",
                        url = mediaUrl,
                        type = linkType
                    ) {
                        this.referer = "$embedOrigin/"
                        this.headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$embedOrigin/")
                    }
                )
                foundFallback = true
            }

            if (!foundFallback) {
                loadExtractor(finalUrl, referer, subtitleCallback) { extLink ->
                    if (seenUrls.add(extLink.url)) {
                        foundFallback = true
                        callback(extLink)
                    }
                }
            }
            return foundFallback
        }
    }
}
