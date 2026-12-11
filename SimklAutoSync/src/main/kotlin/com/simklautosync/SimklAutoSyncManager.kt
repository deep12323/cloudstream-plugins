package com.simklautosync

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.player.AbstractPlayerFragment
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.IPlayer
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.UiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

object SimklAutoSyncManager {
    private const val TAG = "SimklAutoSync"

    private const val RESULT_PHONE_CLASS = "com.lagradost.cloudstream3.ui.result.ResultFragmentPhone"
    private const val RESULT_TV_CLASS = "com.lagradost.cloudstream3.ui.result.ResultFragmentTv"
    private const val GENERATOR_PLAYER_CLASS = "com.lagradost.cloudstream3.ui.player.GeneratorPlayer"

    private enum class ScrobbleState {
        IDLE, STARTED, PAUSED, STOPPED
    }

    private class PlayerWatchSession {
        var watcherJob: Job? = null
        var currentItem: SimklMediaItem? = null
        var currentSyncKey: String? = null
        var scrobbleState: ScrobbleState = ScrobbleState.IDLE
        var lastProgress: Double = 0.0
    }

    private class ResultSession {
        var viewModel: ResultViewModel2? = null
        var syncViewModel: SyncViewModel? = null
        var latestResultData: ResultData? = null
        val episodes = ConcurrentHashMap<Int, ResultEpisode>()
        val baselinePositions = ConcurrentHashMap<Int, Long>()
        var pageObserver: Observer<Resource<ResultData>?>? = null
        var episodesObserver: Observer<Resource<List<ResultEpisode>>?>? = null
        var movieObserver: Observer<Resource<Pair<UiText, ResultEpisode>>?>? = null
        var resumeCheckJob: Job? = null
    }

    @Volatile
    private var isPluginActive = false
    private var isAppLifecycleRegistered = false
    private var appContext: Context? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val hookedActivities = Collections.synchronizedMap(WeakHashMap<FragmentActivity, FragmentManager.FragmentLifecycleCallbacks>())
    private val playerSessions = Collections.synchronizedMap(WeakHashMap<Fragment, PlayerWatchSession>())
    private val resultSessions = Collections.synchronizedMap(WeakHashMap<Fragment, ResultSession>())

    private val cachedSyncByParentId = ConcurrentHashMap<Int, Map<String, String>>()
    private val cachedResponseByParentId = ConcurrentHashMap<Int, LoadResponse>()
    private val inFlightKeys = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val pendingSyncMutex = Any()
    @Volatile
    private var isFlushingPending = false
    @Volatile
    private var didSyncSinceResultPause = false

    private val currentResponseField: Field? by lazy {
        runCatching {
            ResultViewModel2::class.java.getDeclaredField("currentResponse").apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    private val currentIdField: Field? by lazy {
        runCatching {
            ResultViewModel2::class.java.getDeclaredField("currentId").apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    private val syncsField: Field? by lazy {
        runCatching {
            SyncViewModel::class.java.getDeclaredField("syncs").apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            if (isPluginActive && activity is FragmentActivity) {
                hookActivity(activity)
            }
        }

        override fun onActivityStarted(activity: Activity) {
            if (isPluginActive && activity is FragmentActivity) {
                hookActivity(activity)
            }
        }

        override fun onActivityResumed(activity: Activity) {
            if (isPluginActive && activity is FragmentActivity) {
                hookActivity(activity)
            }
        }

        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {
            if (activity is FragmentActivity) {
                unhookActivity(activity)
            }
        }
    }

    fun init(context: Context) {
        isPluginActive = true
        val app = resolveApplication(context)
        appContext = app ?: context.applicationContext ?: context

        if (app != null && !isAppLifecycleRegistered) {
            isAppLifecycleRegistered = true
            app.registerActivityLifecycleCallbacks(activityCallbacks)
        }

        val hookNow = Runnable {
            resolveActivity(context)?.let { if (it is FragmentActivity) hookActivity(it) }
            runCatching { CommonActivity.activity }
                .getOrNull()
                ?.let { if (it is FragmentActivity) hookActivity(it) }
            flushPendingQueueAsync()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hookNow.run()
        } else {
            mainHandler.post(hookNow)
        }
    }

    fun cleanup() {
        isPluginActive = false
        val app = appContext as? Application
        if (app != null && isAppLifecycleRegistered) {
            runCatching { app.unregisterActivityLifecycleCallbacks(activityCallbacks) }
            isAppLifecycleRegistered = false
        }

        mainHandler.post {
            val activities = synchronized(hookedActivities) { hookedActivities.keys.toList() }
            for (activity in activities) {
                unhookActivity(activity)
            }
            synchronized(playerSessions) {
                for (session in playerSessions.values) {
                    session.watcherJob?.cancel()
                }
                playerSessions.clear()
            }
            synchronized(resultSessions) {
                for ((fragment, session) in resultSessions) {
                    detachResultObservers(fragment, session)
                }
                resultSessions.clear()
            }
        }
    }

    private fun resolveApplication(context: Context): Application? {
        var current: Context? = context.applicationContext ?: context
        while (current is ContextWrapper) {
            if (current is Application) return current
            current = current.baseContext
        }
        return current as? Application
    }

    private fun resolveActivity(context: Context): Activity? {
        var current: Context? = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return null
    }

    private fun hookActivity(activity: FragmentActivity) {
        if (!isPluginActive) return
        synchronized(hookedActivities) {
            if (hookedActivities.containsKey(activity)) return
            val callbacks = createFragmentCallbacks()
            hookedActivities[activity] = callbacks
            activity.supportFragmentManager.registerFragmentLifecycleCallbacks(callbacks, true)
            // Attach to any already-mounted fragments if plugin was loaded mid-session
            scanMountedFragments(activity.supportFragmentManager)
        }
    }

    private fun unhookActivity(activity: FragmentActivity) {
        val cb = synchronized(hookedActivities) { hookedActivities.remove(activity) } ?: return
        runCatching { activity.supportFragmentManager.unregisterFragmentLifecycleCallbacks(cb) }
    }

    private fun scanMountedFragments(fm: FragmentManager) {
        for (fragment in fm.fragments) {
            val name = fragment.javaClass.name
            if (fragment.view != null) {
                when (name) {
                    GENERATOR_PLAYER_CLASS -> attachPlayerWatcher(fragment)
                    RESULT_PHONE_CLASS, RESULT_TV_CLASS -> attachResultWatcher(fragment)
                }
            }
            runCatching { scanMountedFragments(fragment.childFragmentManager) }
        }
    }

    private fun createFragmentCallbacks(): FragmentManager.FragmentLifecycleCallbacks {
        return object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentViewCreated(
                fm: FragmentManager,
                f: Fragment,
                v: android.view.View,
                savedInstanceState: Bundle?
            ) {
                if (!isPluginActive) return
                when (f.javaClass.name) {
                    GENERATOR_PLAYER_CLASS -> attachPlayerWatcher(f)
                    RESULT_PHONE_CLASS, RESULT_TV_CLASS -> attachResultWatcher(f)
                }
            }

            override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
                if (!isPluginActive) return
                when (f.javaClass.name) {
                    GENERATOR_PLAYER_CLASS -> attachPlayerWatcher(f)
                    RESULT_PHONE_CLASS, RESULT_TV_CLASS -> onResultFragmentResumed(f)
                }
            }

            override fun onFragmentPaused(fm: FragmentManager, f: Fragment) {
                when (f.javaClass.name) {
                    GENERATOR_PLAYER_CLASS -> onPlayerFragmentPausedOrStopped(f)
                    RESULT_PHONE_CLASS, RESULT_TV_CLASS -> onResultFragmentPaused(f)
                }
            }

            override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
                when (f.javaClass.name) {
                    GENERATOR_PLAYER_CLASS -> detachPlayerWatcher(f)
                    RESULT_PHONE_CLASS, RESULT_TV_CLASS -> detachResultWatcher(f)
                }
            }

            override fun onFragmentDestroyed(fm: FragmentManager, f: Fragment) {
                when (f.javaClass.name) {
                    GENERATOR_PLAYER_CLASS -> detachPlayerWatcher(f)
                    RESULT_PHONE_CLASS, RESULT_TV_CLASS -> detachResultWatcher(f)
                }
            }
        }
    }

    // =========================================================================
    // Built-in Player (GeneratorPlayer) Watch & Live Scrobble Tracking
    // =========================================================================

    private fun attachPlayerWatcher(fragment: Fragment) {
        if (fragment !is GeneratorPlayer) return
        val ctx = appContext ?: fragment.context?.applicationContext ?: return

        val session = synchronized(playerSessions) {
            playerSessions.getOrPut(fragment) { PlayerWatchSession() }
        }
        if (session.watcherJob?.isActive == true) return

        val playerVm = runCatching { ViewModelProvider(fragment)[PlayerGeneratorViewModel::class.java] }.getOrNull() ?: return
        val syncVm = runCatching { ViewModelProvider(fragment)[SyncViewModel::class.java] }.getOrNull()

        session.watcherJob = mainScope.launch {
            while (isActive && isPluginActive && fragment.view != null) {
                runCatching {
                    pollPlayerTick(ctx, fragment, playerVm, syncVm, session)
                }.onFailure {
                    Log.d(TAG, "Player poll tick error: ${it.message}")
                }
                delay(1500L)
            }
        }
    }

    private suspend fun pollPlayerTick(
        ctx: Context,
        fragment: GeneratorPlayer,
        playerVm: PlayerGeneratorViewModel,
        syncVm: SyncViewModel?,
        session: PlayerWatchSession
    ) {
        if (!SimklSyncPrefs.isEnabled(ctx)) return

        val genState = playerVm.state.generatorState
        val episode = genState?.meta as? ResultEpisode ?: return
        val loadResponse = genState.response
            ?: (playerVm.generator as? RepoLinkGenerator)?.page
            ?: cachedResponseByParentId[episode.parentId]

        val extraSync = LinkedHashMap<String, String>().apply {
            cachedSyncByParentId[episode.parentId]?.let { putAll(it) }
            getReflectiveSyncs(syncVm)?.let { putAll(it) }
        }

        val mediaItem = SimklApiClient.buildMediaItemWithFallback(
            context = ctx,
            loadResponse = loadResponse,
            episode = episode,
            extraSyncData = extraSync
        ) ?: return

        if (mediaItem.isMovie && !SimklSyncPrefs.isSyncMoviesEnabled(ctx)) return
        if (!mediaItem.isMovie && !SimklSyncPrefs.isSyncSeriesEnabled(ctx)) return

        // Handle episode switch within the same player session
        if (session.currentSyncKey != null && session.currentSyncKey != mediaItem.syncKey) {
            val prevItem = session.currentItem
            val prevProgress = session.lastProgress
            if (prevItem != null && (session.scrobbleState == ScrobbleState.STARTED || session.scrobbleState == ScrobbleState.PAUSED)) {
                if (SimklSyncPrefs.isLiveScrobbleEnabled(ctx)) {
                    ioScope.launch { SimklApiClient.scrobble("stop", prevItem, prevProgress) }
                }
            }
            session.scrobbleState = ScrobbleState.IDLE
            session.lastProgress = 0.0
        }

        session.currentItem = mediaItem
        session.currentSyncKey = mediaItem.syncKey

        val player: IPlayer? = fragment.player
        val posDur = DataStoreHelper.getViewPos(episode.id)
        val playerPos = player?.getPosition() ?: 0L
        val playerDur = player?.getDuration() ?: 0L
        val position = if (playerPos > 0L) playerPos else (posDur?.position ?: 0L)
        val duration = if (playerDur > 0L) playerDur else (posDur?.duration ?: 0L)
        if (position <= 0L || duration <= 0L) return

        val progressPct = (position.toDouble() * 100.0 / duration.toDouble()).coerceIn(0.0, 100.0)
        session.lastProgress = progressPct

        val isPlaying = player?.getIsPlaying() == true
        val thresholdPct = SimklSyncPrefs.getThresholdPercent(ctx).toDouble()

        if (SimklSyncPrefs.isLiveScrobbleEnabled(ctx) && session.scrobbleState != ScrobbleState.STOPPED) {
            when {
                isPlaying && (session.scrobbleState == ScrobbleState.IDLE || session.scrobbleState == ScrobbleState.PAUSED) -> {
                    session.scrobbleState = ScrobbleState.STARTED
                    ioScope.launch { SimklApiClient.scrobble("start", mediaItem, progressPct) }
                }
                !isPlaying && session.scrobbleState == ScrobbleState.STARTED -> {
                    session.scrobbleState = ScrobbleState.PAUSED
                    ioScope.launch { SimklApiClient.scrobble("pause", mediaItem, progressPct) }
                }
            }
        }

        if (progressPct >= thresholdPct) {
            val synced = syncItemIfNeeded(ctx, mediaItem)
            if (synced && SimklSyncPrefs.isLiveScrobbleEnabled(ctx) && session.scrobbleState != ScrobbleState.STOPPED) {
                session.scrobbleState = ScrobbleState.STOPPED
                ioScope.launch { SimklApiClient.scrobble("stop", mediaItem, progressPct) }
            }
        }
    }

    private fun onPlayerFragmentPausedOrStopped(fragment: Fragment) {
        val ctx = appContext ?: fragment.context?.applicationContext ?: return
        val session = synchronized(playerSessions) { playerSessions[fragment] } ?: return
        val item = session.currentItem ?: return
        if (SimklSyncPrefs.isEnabled(ctx) && SimklSyncPrefs.isLiveScrobbleEnabled(ctx)) {
            if (session.scrobbleState == ScrobbleState.STARTED || session.scrobbleState == ScrobbleState.PAUSED) {
                val pct = session.lastProgress
                session.scrobbleState = ScrobbleState.STOPPED
                ioScope.launch { SimklApiClient.scrobble("stop", item, pct) }
            }
        }
    }

    private fun detachPlayerWatcher(fragment: Fragment) {
        onPlayerFragmentPausedOrStopped(fragment)
        val session = synchronized(playerSessions) { playerSessions.remove(fragment) }
        session?.watcherJob?.cancel()
    }

    // =========================================================================
    // Result Fragment Tracking (Caches IDs & Handles External Players)
    // =========================================================================

    private fun attachResultWatcher(fragment: Fragment) {
        val existing = synchronized(resultSessions) { resultSessions[fragment] }
        if (existing != null) return

        val vm = runCatching { ViewModelProvider(fragment)[ResultViewModel2::class.java] }.getOrNull() ?: return
        val syncVm = runCatching { ViewModelProvider(fragment)[SyncViewModel::class.java] }.getOrNull()

        val session = ResultSession().apply {
            viewModel = vm
            syncViewModel = syncVm
        }
        synchronized(resultSessions) {
            resultSessions[fragment] = session
        }

        val owner = runCatching { fragment.viewLifecycleOwner }.getOrNull() ?: fragment

        val pageObs = Observer<Resource<ResultData>?> { res ->
            if (res is Resource.Success) {
                session.latestResultData = res.value
                cacheCurrentResponse(vm, res.value)
            }
        }
        val epObs = Observer<Resource<List<ResultEpisode>>?> { res ->
            if (res is Resource.Success) {
                for (ep in res.value) {
                    session.episodes[ep.id] = ep
                    session.baselinePositions.putIfAbsent(ep.id, DataStoreHelper.getViewPos(ep.id)?.position ?: 0L)
                }
            }
        }
        val movieObs = Observer<Resource<Pair<UiText, ResultEpisode>>?> { res ->
            if (res is Resource.Success) {
                val ep = res.value.second
                session.episodes[ep.id] = ep
                session.baselinePositions.putIfAbsent(ep.id, DataStoreHelper.getViewPos(ep.id)?.position ?: 0L)
            }
        }

        session.pageObserver = pageObs
        session.episodesObserver = epObs
        session.movieObserver = movieObs

        vm.page.observe(owner, pageObs)
        vm.episodes.observe(owner, epObs)
        vm.movie.observe(owner, movieObs)
    }

    private fun onResultFragmentPaused(fragment: Fragment) {
        val session = synchronized(resultSessions) { resultSessions[fragment] } ?: return
        for (epId in session.episodes.keys) {
            val pos = DataStoreHelper.getViewPos(epId)?.position ?: 0L
            session.baselinePositions[epId] = pos
        }
    }

    private fun onResultFragmentResumed(fragment: Fragment) {
        attachResultWatcher(fragment)
        val ctx = appContext ?: fragment.context?.applicationContext ?: return
        val session = synchronized(resultSessions) { resultSessions[fragment] } ?: return

        session.resumeCheckJob?.cancel()
        session.resumeCheckJob = mainScope.launch {
            // Wait briefly so External Player onActivityResult / DynamicPlayerAction.onResult finishes writing DataStoreHelper
            delay(650L)
            if (!isActive || !isPluginActive) return@launch

            flushPendingQueueAsync()

            val vm = session.viewModel
            if (vm != null) {
                cacheCurrentResponse(vm, session.latestResultData)
            }

            if (SimklSyncPrefs.isEnabled(ctx) && SimklSyncPrefs.isExternalSyncEnabled(ctx)) {
                checkExternalPlayerProgress(ctx, session)
            }

            if (didSyncSinceResultPause) {
                didSyncSinceResultPause = false
                runCatching { session.syncViewModel?.updateUserData() }
            }
        }
    }

    private suspend fun checkExternalPlayerProgress(ctx: Context, session: ResultSession) {
        val vm = session.viewModel ?: return
        val loadResp = getReflectiveCurrentResponse(vm)
        val parentId = getReflectiveCurrentId(vm) ?: loadResp?.let { cachedIdForResponse(session) }
        val extraSync = LinkedHashMap<String, String>().apply {
            session.latestResultData?.syncData?.let { putAll(it) }
            if (parentId != null) {
                cachedSyncByParentId[parentId]?.let { putAll(it) }
            }
            getReflectiveSyncs(session.syncViewModel)?.let { putAll(it) }
        }

        val candidates = LinkedHashMap<Int, ResultEpisode>()
        candidates.putAll(session.episodes)
        runCatching { getKey<ResultEpisode>("last_opened") }.getOrNull()?.let { lastEp ->
            if (parentId == null || lastEp.parentId == parentId) {
                candidates.putIfAbsent(lastEp.id, lastEp)
            }
        }

        val thresholdPct = SimklSyncPrefs.getThresholdPercent(ctx).toDouble()
        for ((epId, ep) in candidates) {
            val posDur = DataStoreHelper.getViewPos(epId) ?: continue
            val baseline = session.baselinePositions[epId] ?: posDur.position
            session.baselinePositions[epId] = posDur.position

            if (posDur.position <= baseline || posDur.duration <= 0L) continue
            val progressPct = (posDur.position.toDouble() * 100.0 / posDur.duration.toDouble()).coerceIn(0.0, 100.0)
            if (progressPct < thresholdPct) continue

            val effectiveResp = loadResp ?: cachedResponseByParentId[ep.parentId]
            val item = SimklApiClient.buildMediaItemWithFallback(
                context = ctx,
                loadResponse = effectiveResp,
                episode = ep,
                extraSyncData = extraSync,
                fallbackTitle = session.latestResultData?.title
            ) ?: continue

            if (item.isMovie && !SimklSyncPrefs.isSyncMoviesEnabled(ctx)) continue
            if (!item.isMovie && !SimklSyncPrefs.isSyncSeriesEnabled(ctx)) continue

            syncItemIfNeeded(ctx, item)
        }
    }

    private fun cachedIdForResponse(session: ResultSession): Int? {
        return session.episodes.values.firstOrNull()?.parentId
    }

    private fun detachResultWatcher(fragment: Fragment) {
        val session = synchronized(resultSessions) { resultSessions.remove(fragment) } ?: return
        session.resumeCheckJob?.cancel()
        detachResultObservers(fragment, session)
    }

    private fun detachResultObservers(fragment: Fragment, session: ResultSession) {
        val vm = session.viewModel ?: return
        session.pageObserver?.let { runCatching { vm.page.removeObserver(it) } }
        session.episodesObserver?.let { runCatching { vm.episodes.removeObserver(it) } }
        session.movieObserver?.let { runCatching { vm.movie.removeObserver(it) } }
    }

    private fun cacheCurrentResponse(vm: ResultViewModel2, resultData: ResultData?) {
        val resp = getReflectiveCurrentResponse(vm)
        val id = getReflectiveCurrentId(vm)
        if (id != null && resp != null) {
            cachedResponseByParentId[id] = resp
        }
        val mergedSync = LinkedHashMap<String, String>()
        resp?.syncData?.let { mergedSync.putAll(it) }
        resultData?.syncData?.let { mergedSync.putAll(it) }
        if (id != null && mergedSync.isNotEmpty()) {
            cachedSyncByParentId[id] = mergedSync
        }
    }

    private fun getReflectiveCurrentResponse(vm: ResultViewModel2): LoadResponse? {
        return runCatching { currentResponseField?.get(vm) as? LoadResponse }.getOrNull()
    }

    private fun getReflectiveCurrentId(vm: ResultViewModel2): Int? {
        return runCatching { currentIdField?.get(vm) as? Int }.getOrNull()
    }

    @Suppress("UNCHECKED_CAST")
    private fun getReflectiveSyncs(syncVm: SyncViewModel?): Map<String, String>? {
        if (syncVm == null) return null
        return runCatching { syncsField?.get(syncVm) as? Map<String, String> }.getOrNull()
    }

    // =========================================================================
    // Core Sync & Offline Queue Execution
    // =========================================================================

    private suspend fun syncItemIfNeeded(ctx: Context, item: SimklMediaItem): Boolean {
        if (SimklSyncPrefs.wasRecentlySynced(ctx, item.syncKey)) {
            return true
        }
        if (!inFlightKeys.add(item.syncKey)) {
            return false
        }

        return try {
            val watchedAt = SimklApiClient.formatUtcIso()
            val outcome = withContext(Dispatchers.IO) {
                SimklApiClient.syncHistory(ctx, item, watchedAt)
            }
            when (outcome) {
                SyncOutcome.SUCCESS -> {
                    didSyncSinceResultPause = true
                    SimklSyncPrefs.removePending(ctx, item.syncKey)
                    if (SimklSyncPrefs.isShowToastEnabled(ctx)) {
                        showToast("Simkl: Synced ${item.displayLabel}")
                    }
                    true
                }
                SyncOutcome.RETRYABLE_ERROR -> {
                    SimklSyncPrefs.enqueuePending(
                        ctx,
                        PendingSyncItem(
                            key = item.syncKey,
                            title = item.title,
                            year = item.year,
                            isMovie = item.isMovie,
                            season = item.season,
                            episode = item.episode,
                            ids = item.ids,
                            watchedAtIso = watchedAt,
                            createdAtMs = System.currentTimeMillis()
                        )
                    )
                    false
                }
                SyncOutcome.NOT_LOGGED_IN, SyncOutcome.INVALID_PAYLOAD -> false
            }
        } finally {
            inFlightKeys.remove(item.syncKey)
        }
    }

    fun flushPendingQueueAsync(onComplete: ((syncedCount: Int, remainingCount: Int) -> Unit)? = null) {
        val ctx = appContext ?: return
        if (!SimklSyncPrefs.isEnabled(ctx)) {
            onComplete?.invoke(0, SimklSyncPrefs.getPendingQueue(ctx).size)
            return
        }
        synchronized(pendingSyncMutex) {
            if (isFlushingPending) return
            isFlushingPending = true
        }

        ioScope.launch {
            var syncedCount = 0
            try {
                if (SimklApiClient.getAuthToken() == null) return@launch
                val pending = SimklSyncPrefs.getPendingQueue(ctx)
                for (entry in pending) {
                    if (SimklSyncPrefs.wasRecentlySynced(ctx, entry.key)) {
                        SimklSyncPrefs.removePending(ctx, entry.key)
                        continue
                    }
                    val displayLabel = if (entry.isMovie) {
                        if (entry.year != null) "${entry.title} (${entry.year})" else entry.title
                    } else if (entry.season != null && entry.season > 0) {
                        "${entry.title} S${entry.season.toString().padStart(2, '0')}E${entry.episode.toString().padStart(2, '0')}"
                    } else {
                        "${entry.title} E${entry.episode.toString().padStart(2, '0')}"
                    }
                    val item = SimklMediaItem(
                        title = entry.title,
                        year = entry.year,
                        isMovie = entry.isMovie,
                        season = entry.season,
                        episode = entry.episode,
                        ids = entry.ids,
                        syncKey = entry.key,
                        displayLabel = displayLabel
                    )
                    when (SimklApiClient.syncHistory(ctx, item, entry.watchedAtIso)) {
                        SyncOutcome.SUCCESS -> {
                            SimklSyncPrefs.removePending(ctx, entry.key)
                            syncedCount++
                            didSyncSinceResultPause = true
                        }
                        SyncOutcome.INVALID_PAYLOAD -> {
                            SimklSyncPrefs.removePending(ctx, entry.key)
                        }
                        SyncOutcome.NOT_LOGGED_IN, SyncOutcome.RETRYABLE_ERROR -> break
                    }
                }
            } finally {
                val remaining = SimklSyncPrefs.getPendingQueue(ctx).size
                isFlushingPending = false
                if (onComplete != null) {
                    mainHandler.post { onComplete(syncedCount, remaining) }
                }
            }
        }
    }

    private fun showToast(message: String) {
        mainHandler.post {
            runCatching { CommonActivity.showToast(message, 0) }
        }
    }
}
