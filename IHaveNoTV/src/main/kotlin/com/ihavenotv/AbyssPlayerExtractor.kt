package com.ihavenotv

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

open class AbyssPlayerExtractor : ExtractorApi() {
    override val name = "AbyssPlayer"
    override val mainUrl = "https://abyssplayer.com"
    override val requiresReferer = true

    data class AbyssPayload(
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("md5_id") val md5Id: Long? = null,
        @JsonProperty("user_id") val userId: Long? = null,
        @JsonProperty("media") val media: String? = null,
    )

    data class AbyssMediaRoot(
        @JsonProperty("mp4") val mp4: AbyssMp4? = null,
    )

    data class AbyssMp4(
        @JsonProperty("sources") val sources: List<AbyssSource> = emptyList(),
        @JsonProperty("domains") val domains: List<String> = emptyList(),
    )

    data class AbyssSource(
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("res_id") val resId: Int? = null,
        @JsonProperty("size") val size: Long? = null,
        @JsonProperty("codec") val codec: String? = null,
        @JsonProperty("status") val status: Boolean? = true,
        @JsonProperty("sub") val sub: String? = null,
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val normalizedUrl = if (url.startsWith("//")) "https:$url" else url
        val embedReferer = referer ?: "https://ihavenotv.com/"

        // Handle optional query-string subtitle proxy parameter if present
        emitQuerySubtitles(normalizedUrl, subtitleCallback)

        val html = app.get(
            normalizedUrl,
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Referer" to embedReferer,
            ),
        ).text

        val datasMatch = Regex("""datas\s*=\s*"([^"]+)"""").find(html) ?: return
        val datasB64 = datasMatch.groupValues[1]
        val payloadBytes = base64Decode(datasB64)
        val payloadStr = String(payloadBytes, Charsets.ISO_8859_1)
        val payload = tryParseJson<AbyssPayload>(payloadStr) ?: return

        val slug = payload.slug ?: return
        val md5Id = payload.md5Id ?: return
        val userId = payload.userId ?: return
        val rawMedia = payload.media ?: return

        val mediaJson = if (rawMedia.trimStart().startsWith("{")) {
            rawMedia
        } else {
            val keyHex = md5HexUtf8("$userId:$slug:$md5Id")
            val keyBytes = keyHex.toByteArray(Charsets.US_ASCII)
            val cipherBytes = ByteArray(rawMedia.length) { idx ->
                (rawMedia[idx].code and 0xFF).toByte()
            }
            val plainBytes = aesCtrTransform(Cipher.DECRYPT_MODE, keyBytes, cipherBytes)
            String(plainBytes, Charsets.UTF_8)
        }

        val mediaRoot = tryParseJson<AbyssMediaRoot>(mediaJson) ?: return
        val mp4 = mediaRoot.mp4 ?: return
        if (mp4.sources.isEmpty() || mp4.domains.isEmpty()) return

        // Group mirrors per quality label, preferring non-av1 & active streams, sorted highest quality first
        val grouped = mp4.sources
            .filter { it.status != false && (it.size ?: 0L) > 0L && it.resId != null }
            .sortedByDescending { qualityRank(it.label) }
            .groupBy { it.label ?: "Unknown" }

        for ((label, candidates) in grouped) {
            val orderedCandidates = candidates.sortedWith(
                compareBy<AbyssSource> { if (it.codec.equals("av1", ignoreCase = true)) 1 else 0 }
                    .thenBy { it.size ?: Long.MAX_VALUE },
            )

            var emitted = false
            for (src in orderedCandidates) {
                val size = src.size ?: continue
                val resId = src.resId ?: continue
                val domain = src.sub?.let { sub ->
                    mp4.domains.firstOrNull { it.contains(sub) }
                } ?: mp4.domains[(size % mp4.domains.size).toInt()]

                val pathStr = "/mp4/$md5Id/$resId/$size?v=$slug"
                val token = signSoraPath(pathStr, size)
                val soraUrl = "https://$domain/sora/$size/$token"

                val resolvedUrl = resolveDirectStreamUrl(soraUrl) ?: continue
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} $label",
                        url = resolvedUrl,
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.quality = getQualityFromName(label)
                        this.referer = "https://abyssplayer.com/"
                    },
                )
                emitted = true
                break
            }

            if (!emitted && orderedCandidates.isNotEmpty()) {
                val fallbackSrc = orderedCandidates.first()
                val size = fallbackSrc.size ?: continue
                val resId = fallbackSrc.resId ?: continue
                val domain = fallbackSrc.sub?.let { sub ->
                    mp4.domains.firstOrNull { it.contains(sub) }
                } ?: mp4.domains[(size % mp4.domains.size).toInt()]
                val token = signSoraPath("/mp4/$md5Id/$resId/$size?v=$slug", size)
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "${this.name} $label",
                        url = "https://$domain/sora/$size/$token",
                        type = ExtractorLinkType.VIDEO,
                    ) {
                        this.quality = getQualityFromName(label)
                        this.referer = "https://abyssplayer.com/"
                    },
                )
            }
        }
    }

    private suspend fun emitQuerySubtitles(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
    ) {
        val query = runCatching { URI(embedUrl).rawQuery }.getOrNull() ?: return
        val params = query.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else pair.substring(0, idx) to java.net.URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()

        val subUrl = params["sub"] ?: params["subtitle"] ?: return
        if (!subUrl.startsWith("http://") && !subUrl.startsWith("https://")) return
        val lang = params["lang"] ?: params["sub-lang"] ?: "English"
        val proxyUrl = "https://cdn.iamcdn.net/proxy/subtitle?url=${URLEncoder.encode(subUrl, "UTF-8")}"
        subtitleCallback.invoke(newSubtitleFile(lang, proxyUrl))
    }

    private suspend fun resolveDirectStreamUrl(soraUrl: String): String? {
        return runCatching {
            val resp = app.get(
                soraUrl,
                headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Referer" to "https://abyssplayer.com/",
                    "Range" to "bytes=0-0",
                ),
                allowRedirects = false,
            )
            val loc = resp.headers["Location"] ?: resp.headers["location"]
            when {
                !loc.isNullOrBlank() -> if (loc.startsWith("//")) "https:$loc" else loc
                resp.code in 200..299 -> soraUrl
                else -> null
            }
        }.getOrNull()
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        private const val B64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        private fun qualityRank(label: String?): Int {
            return label?.filter { it.isDigit() }?.toIntOrNull() ?: Qualities.Unknown.value
        }

        /**
         * Emulates abyssplayer's npm `md5(number)` quirk: passing a numeric `size` directly
         * to `md5()` coerces each decimal digit to its numeric value (0..9) instead of ASCII (0x30..0x39).
         */
        internal fun signSoraPath(pathStr: String, sizeNum: Long): String {
            val s = sizeNum.toString()
            val numBytes = ByteArray(s.length) { idx ->
                (s[idx].code - '0'.code).coerceIn(0, 9).toByte()
            }
            val digestHex = md5HexBytes(numBytes)
            val keyBytes = digestHex.toByteArray(Charsets.US_ASCII)
            val encrypted = aesCtrTransform(
                Cipher.ENCRYPT_MODE,
                keyBytes,
                pathStr.toByteArray(Charsets.UTF_8),
            )
            val b1 = base64EncodeNoPad(encrypted)
            return base64EncodeNoPad(b1.toByteArray(Charsets.US_ASCII))
        }

        internal fun md5HexUtf8(input: String): String =
            md5HexBytes(input.toByteArray(Charsets.UTF_8))

        private fun md5HexBytes(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("MD5").digest(bytes)
            val sb = StringBuilder(32)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(Character.forDigit(v ushr 4, 16))
                sb.append(Character.forDigit(v and 0x0F, 16))
            }
            return sb.toString()
        }

        internal fun aesCtrTransform(mode: Int, keyBytes: ByteArray, data: ByteArray): ByteArray {
            val iv = keyBytes.copyOfRange(0, 16)
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(mode, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
            return cipher.doFinal(data)
        }

        internal fun base64EncodeNoPad(bytes: ByteArray): String {
            val sb = StringBuilder((bytes.size * 4 + 2) / 3)
            var i = 0
            while (i < bytes.size) {
                val b0 = bytes[i].toInt() and 0xFF
                val hasB1 = i + 1 < bytes.size
                val hasB2 = i + 2 < bytes.size
                val b1 = if (hasB1) bytes[i + 1].toInt() and 0xFF else 0
                val b2 = if (hasB2) bytes[i + 2].toInt() and 0xFF else 0
                val triple = (b0 shl 16) or (b1 shl 8) or b2
                sb.append(B64_ALPHABET[(triple ushr 18) and 0x3F])
                sb.append(B64_ALPHABET[(triple ushr 12) and 0x3F])
                if (hasB1) sb.append(B64_ALPHABET[(triple ushr 6) and 0x3F])
                if (hasB2) sb.append(B64_ALPHABET[triple and 0x3F])
                i += 3
            }
            return sb.toString()
        }

        internal fun base64Decode(input: String): ByteArray {
            val rev = IntArray(256) { -1 }
            for (idx in B64_ALPHABET.indices) {
                rev[B64_ALPHABET[idx].code] = idx
            }
            rev['-'.code] = 62
            rev['_'.code] = 63

            val cleaned = input.filter { ch ->
                ch.code < 256 && (rev[ch.code] >= 0 || ch == '=')
            }
            val out = ArrayList<Byte>((cleaned.length * 3) / 4)
            var i = 0
            while (i + 1 < cleaned.length) {
                val c0 = cleaned[i]
                val c1 = cleaned[i + 1]
                if (c0 == '=' || c1 == '=') break
                val v0 = rev[c0.code]
                val v1 = rev[c1.code]
                val c2 = if (i + 2 < cleaned.length) cleaned[i + 2] else '='
                val c3 = if (i + 3 < cleaned.length) cleaned[i + 3] else '='
                val v2 = if (c2 == '=') 0 else rev[c2.code]
                val v3 = if (c3 == '=') 0 else rev[c3.code]

                val triple = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
                out.add(((triple ushr 16) and 0xFF).toByte())
                if (c2 != '=') out.add(((triple ushr 8) and 0xFF).toByte())
                if (c3 != '=') out.add((triple and 0xFF).toByte())
                i += 4
            }
            return out.toByteArray()
        }
    }
}
