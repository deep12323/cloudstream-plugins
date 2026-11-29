package com.flixmirror

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty

@JsonIgnoreProperties(ignoreUnknown = true)
data class FlixItem(
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("year") val year: String? = null,
    @JsonProperty("rating") val rating: String? = null,
    @JsonProperty("quality") val quality: String? = null,
    @JsonProperty("langs") val langs: List<String>? = null,
    @JsonProperty("poster") val poster: String? = null,
    @JsonProperty("backdrop") val backdrop: String? = null,
    @JsonProperty("synopsis") val synopsis: String? = null,
    @JsonProperty("imdb_id") val imdb_id: String? = null,
    @JsonProperty("embed_url") val embed_url: String? = null,
    @JsonProperty("ott_network") val ott_network: String? = null,
    @JsonProperty("country") val country: String? = null,
    @JsonProperty("orig_language") val orig_language: String? = null,
    @JsonProperty("release_date") val release_date: String? = null,
    @JsonProperty("release_date_display") val release_date_display: String? = null,
    @JsonProperty("genres") val genres: List<String>? = null,
    @JsonProperty("industry") val industry: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class HomeResponse(
    @JsonProperty("ok") val ok: Boolean = false,
    @JsonProperty("hero_slides") val hero_slides: List<FlixItem> = emptyList(),
    @JsonProperty("trending") val trending: List<FlixItem> = emptyList(),
    @JsonProperty("latest") val latest: List<FlixItem> = emptyList(),
    @JsonProperty("bollywood") val bollywood: List<FlixItem> = emptyList(),
    @JsonProperty("hollywood") val hollywood: List<FlixItem> = emptyList(),
    @JsonProperty("kollywood") val kollywood: List<FlixItem> = emptyList(),
    @JsonProperty("korean") val korean: List<FlixItem> = emptyList(),
    @JsonProperty("series") val series: List<FlixItem> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CatalogResponse(
    @JsonProperty("ok") val ok: Boolean = false,
    @JsonProperty("total") val total: Int = 0,
    @JsonProperty("page") val page: Int = 1,
    @JsonProperty("pages") val pages: Int = 1,
    @JsonProperty("has_next") val has_next: Boolean = false,
    @JsonProperty("items") val items: List<FlixItem> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FlixSearchResponse(
    @JsonProperty("ok") val ok: Boolean = false,
    @JsonProperty("count") val count: Int = 0,
    @JsonProperty("total") val total: Int? = null,
    @JsonProperty("page") val page: Int = 1,
    @JsonProperty("pages") val pages: Int = 1,
    @JsonProperty("has_next") val has_next: Boolean = false,
    @JsonProperty("results") val results: List<FlixItem> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ItemSlugResponse(
    @JsonProperty("ok") val ok: Boolean = false,
    @JsonProperty("item") val item: FlixItem? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class DetailsResponse(
    @JsonProperty("ok") val ok: Boolean = false,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("imdb_id") val imdb_id: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("synopsis") val synopsis: String? = null,
    @JsonProperty("director") val director: String? = null,
    @JsonProperty("cast") val cast: List<String>? = null,
    @JsonProperty("genres") val genres: List<String>? = null,
    @JsonProperty("imdb_rating") val imdb_rating: String? = null,
    @JsonProperty("year") val year: String? = null,
    @JsonProperty("runtime") val runtime: String? = null,
    @JsonProperty("country") val country: String? = null,
    @JsonProperty("orig_language") val orig_language: String? = null,
    @JsonProperty("backdrop") val backdrop: String? = null,
    @JsonProperty("poster") val poster: String? = null,
    @JsonProperty("totalSeasons") val totalSeasons: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class LangInfo(
    @JsonProperty("code") val code: String? = null,
    @JsonProperty("name") val name: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class QualityInfo(
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("height") val height: Int? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamServer(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("url") val url: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamEpisode(
    @JsonProperty("number") val number: Int = 0,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("runtime") val runtime: Int? = null,
    @JsonProperty("still") val still: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("stream_url") val stream_url: String? = null,
    @JsonProperty("proxy_url") val proxy_url: String? = null,
    @JsonProperty("languages") val languages: List<LangInfo>? = null,
    @JsonProperty("qualities") val qualities: List<QualityInfo>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamSeason(
    @JsonProperty("season_number") val season_number: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("episodes") val episodes: List<StreamEpisode> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StreamResponse(
    @JsonProperty("ok") val ok: Boolean = false,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("stream_url") val stream_url: String? = null,
    @JsonProperty("proxy_url") val proxy_url: String? = null,
    @JsonProperty("is_series") val is_series: Boolean = false,
    @JsonProperty("provider") val provider: String? = null,
    @JsonProperty("servers") val servers: List<StreamServer> = emptyList(),
    @JsonProperty("seasons") val seasons: List<StreamSeason> = emptyList()
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PlayDriveStream(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("version_slug") val version_slug: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("m3u8_url") val m3u8_url: String? = null,
    @JsonProperty("m3u8_path") val m3u8_path: String? = null,
    @JsonProperty("domain_name") val domain_name: String? = null,
    @JsonProperty("languages") val languages: List<LangInfo>? = null,
    @JsonProperty("qualities") val qualities: List<QualityInfo>? = null,
    @JsonProperty("print_name") val print_name: String? = null,
    @JsonProperty("has_imax") val has_imax: Boolean = false
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PlayDriveItem(
    @JsonProperty("video_url") val video_url: String? = null,
    @JsonProperty("languages") val languages: List<LangInfo>? = null,
    @JsonProperty("qualities") val qualities: List<QualityInfo>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PlayDrivePlayData(
    @JsonProperty("ok") val ok: Boolean = false,
    @JsonProperty("streams") val streams: List<PlayDriveStream> = emptyList(),
    @JsonProperty("item") val item: PlayDriveItem? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class FlixLinkPayload(
    @JsonProperty("embedUrl") val embedUrl: String? = null,
    @JsonProperty("imdbId") val imdbId: String? = null,
    @JsonProperty("mediaType") val mediaType: String = "movie",
    @JsonProperty("seasonNum") val seasonNum: Int? = null,
    @JsonProperty("epNum") val epNum: Int? = null,
    @JsonProperty("directProxyUrl") val directProxyUrl: String? = null,
    @JsonProperty("directStreamUrl") val directStreamUrl: String? = null,
    @JsonProperty("qualities") val qualities: List<QualityInfo>? = null,
    @JsonProperty("languages") val languages: List<LangInfo>? = null
)
