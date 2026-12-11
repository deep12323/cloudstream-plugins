package com.simklautosync

import android.content.Context
import android.content.SharedPreferences
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue

@JsonIgnoreProperties(ignoreUnknown = true)
data class SyncLogEntry(
    val key: String,
    val label: String,
    val status: String,
    val timestampMs: Long
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PendingSyncItem(
    val key: String,
    val title: String,
    val year: Int?,
    val isMovie: Boolean,
    val season: Int?,
    val episode: Int,
    val ids: Map<String, Any>,
    val watchedAtIso: String,
    val createdAtMs: Long
)

object SimklSyncPrefs {
    private const val PREFS_NAME = "simkl_auto_sync_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SYNC_MOVIES = "sync_movies"
    private const val KEY_SYNC_SERIES = "sync_series"
    private const val KEY_LIVE_SCROBBLE = "live_scrobble"
    private const val KEY_EXTERNAL_SYNC = "external_player_sync"
    private const val KEY_SHOW_TOAST = "show_toast"
    private const val KEY_TITLE_FALLBACK = "title_fallback"
    private const val KEY_THRESHOLD_PCT = "threshold_pct"
    private const val KEY_SYNCED_KEYS_JSON = "synced_keys_json"
    private const val KEY_RECENT_LOGS_JSON = "recent_logs_json"
    private const val KEY_PENDING_QUEUE_JSON = "pending_queue_json"
    private const val KEY_TITLE_CACHE_JSON = "title_id_cache_json"

    // Prevent accidental double-sync of the exact same item within 12 hours
    private const val DEDUPE_WINDOW_MS = 12L * 60L * 60L * 1000L
    private const val MAX_SYNCED_KEYS = 400
    private const val MAX_RECENT_LOGS = 30
    private const val MAX_PENDING_QUEUE = 50
    private const val MAX_TITLE_CACHE = 300

    val THRESHOLD_OPTIONS = listOf(70, 75, 80, 85, 90)

    private val lock = Any()
    private val mapper = jacksonObjectMapper().apply {
        configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)
    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun isSyncMoviesEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_SYNC_MOVIES, true)
    fun setSyncMoviesEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SYNC_MOVIES, value).apply()
    }

    fun isSyncSeriesEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_SYNC_SERIES, true)
    fun setSyncSeriesEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SYNC_SERIES, value).apply()
    }

    fun isLiveScrobbleEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_LIVE_SCROBBLE, true)
    fun setLiveScrobbleEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_LIVE_SCROBBLE, value).apply()
    }

    fun isExternalSyncEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_EXTERNAL_SYNC, true)
    fun setExternalSyncEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_EXTERNAL_SYNC, value).apply()
    }

    fun isShowToastEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_SHOW_TOAST, true)
    fun setShowToastEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_TOAST, value).apply()
    }

    fun isTitleFallbackEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_TITLE_FALLBACK, true)
    fun setTitleFallbackEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_TITLE_FALLBACK, value).apply()
    }

    fun getThresholdPercent(context: Context): Int =
        prefs(context).getInt(KEY_THRESHOLD_PCT, 80).coerceIn(50, 99)

    fun setThresholdPercent(context: Context, pct: Int) {
        prefs(context).edit().putInt(KEY_THRESHOLD_PCT, pct.coerceIn(50, 99)).apply()
    }

    fun wasRecentlySynced(context: Context, key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        synchronized(lock) {
            val map = readSyncedMapLocked(context)
            val ts = map[key] ?: return false
            return (nowMs - ts) < DEDUPE_WINDOW_MS
        }
    }

    fun markSynced(context: Context, key: String, label: String, status: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val map = readSyncedMapLocked(context)
            map[key] = nowMs
            // Trim oldest entries if over limit
            if (map.size > MAX_SYNCED_KEYS) {
                val sorted = map.entries.sortedBy { it.value }
                val toRemove = map.size - MAX_SYNCED_KEYS
                for (i in 0 until toRemove) {
                    map.remove(sorted[i].key)
                }
            }
            val logs = readLogsLocked(context).toMutableList()
            logs.add(0, SyncLogEntry(key = key, label = label, status = status, timestampMs = nowMs))
            if (logs.size > MAX_RECENT_LOGS) {
                logs.subList(MAX_RECENT_LOGS, logs.size).clear()
            }
            prefs(context).edit()
                .putString(KEY_SYNCED_KEYS_JSON, mapper.writeValueAsString(map))
                .putString(KEY_RECENT_LOGS_JSON, mapper.writeValueAsString(logs))
                .apply()
        }
    }

    fun recordLogOnly(context: Context, key: String, label: String, status: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val logs = readLogsLocked(context).toMutableList()
            logs.add(0, SyncLogEntry(key = key, label = label, status = status, timestampMs = nowMs))
            if (logs.size > MAX_RECENT_LOGS) {
                logs.subList(MAX_RECENT_LOGS, logs.size).clear()
            }
            prefs(context).edit()
                .putString(KEY_RECENT_LOGS_JSON, mapper.writeValueAsString(logs))
                .apply()
        }
    }

    fun getRecentLogs(context: Context): List<SyncLogEntry> {
        synchronized(lock) {
            return readLogsLocked(context)
        }
    }

    fun enqueuePending(context: Context, item: PendingSyncItem) {
        synchronized(lock) {
            val queue = readPendingLocked(context).toMutableList()
            queue.removeAll { it.key == item.key }
            queue.add(item)
            while (queue.size > MAX_PENDING_QUEUE) {
                queue.removeAt(0)
            }
            prefs(context).edit()
                .putString(KEY_PENDING_QUEUE_JSON, mapper.writeValueAsString(queue))
                .apply()
        }
    }

    fun getPendingQueue(context: Context): List<PendingSyncItem> {
        synchronized(lock) {
            return readPendingLocked(context)
        }
    }

    fun removePending(context: Context, key: String) {
        synchronized(lock) {
            val queue = readPendingLocked(context).toMutableList()
            if (queue.removeAll { it.key == key }) {
                prefs(context).edit()
                    .putString(KEY_PENDING_QUEUE_JSON, mapper.writeValueAsString(queue))
                    .apply()
            }
        }
    }

    fun clearHistoryAndCache(context: Context) {
        synchronized(lock) {
            prefs(context).edit()
                .remove(KEY_SYNCED_KEYS_JSON)
                .remove(KEY_RECENT_LOGS_JSON)
                .remove(KEY_PENDING_QUEUE_JSON)
                .remove(KEY_TITLE_CACHE_JSON)
                .apply()
        }
    }

    fun getCachedTitleIds(context: Context, cacheKey: String): Map<String, Any>? {
        synchronized(lock) {
            val map = readTitleCacheLocked(context)
            return map[cacheKey]
        }
    }

    fun putCachedTitleIds(context: Context, cacheKey: String, ids: Map<String, Any>) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            val map = readTitleCacheLocked(context)
            map.remove(cacheKey)
            map[cacheKey] = ids
            while (map.size > MAX_TITLE_CACHE) {
                val eldest = map.keys.firstOrNull() ?: break
                map.remove(eldest)
            }
            prefs(context).edit()
                .putString(KEY_TITLE_CACHE_JSON, mapper.writeValueAsString(map))
                .apply()
        }
    }

    private fun readTitleCacheLocked(context: Context): LinkedHashMap<String, Map<String, Any>> {
        val raw = prefs(context).getString(KEY_TITLE_CACHE_JSON, null) ?: return LinkedHashMap()
        return runCatching {
            mapper.readValue<LinkedHashMap<String, Map<String, Any>>>(raw)
        }.getOrElse { LinkedHashMap() }
    }

    private fun readSyncedMapLocked(context: Context): MutableMap<String, Long> {
        val raw = prefs(context).getString(KEY_SYNCED_KEYS_JSON, null) ?: return LinkedHashMap()
        return runCatching {
            mapper.readValue<LinkedHashMap<String, Long>>(raw)
        }.getOrElse { LinkedHashMap() }
    }

    private fun readLogsLocked(context: Context): List<SyncLogEntry> {
        val raw = prefs(context).getString(KEY_RECENT_LOGS_JSON, null) ?: return emptyList()
        return runCatching {
            mapper.readValue<List<SyncLogEntry>>(raw)
        }.getOrElse { emptyList() }
    }

    private fun readPendingLocked(context: Context): List<PendingSyncItem> {
        val raw = prefs(context).getString(KEY_PENDING_QUEUE_JSON, null) ?: return emptyList()
        return runCatching {
            mapper.readValue<List<PendingSyncItem>>(raw)
        }.getOrElse { emptyList() }
    }
}
