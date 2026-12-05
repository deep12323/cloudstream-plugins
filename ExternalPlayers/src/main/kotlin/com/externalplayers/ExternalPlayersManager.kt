package com.externalplayers

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.actions.VideoClickActionHolder
import com.lagradost.cloudstream3.actions.temp.CopyClipboardAction
import com.lagradost.cloudstream3.actions.temp.PlayInBrowserAction
import com.lagradost.cloudstream3.actions.temp.ViewM3U8Action
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.ui.result.ACTION_DOWNLOAD_EPISODE
import com.lagradost.cloudstream3.ui.result.ACTION_DOWNLOAD_MIRROR
import com.lagradost.cloudstream3.ui.result.ACTION_PLAY_EPISODE_IN_PLAYER
import com.lagradost.cloudstream3.ui.result.ResultFragmentPhone
import com.lagradost.cloudstream3.ui.result.ResultFragmentTv
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.SelectPopup
import java.lang.reflect.Field
import java.util.Collections
import java.util.WeakHashMap

object ExternalPlayersManager {
    private const val TAG = "ExternalPlayersManager"
    private const val PREFS_NAME = "external_players_prefs"
    private const val KEY_PLAYERS_JSON = "configured_players_json"

    private const val PLAY_IN_BROWSER_CLASS = "com.lagradost.cloudstream3.actions.temp.PlayInBrowserAction"
    private const val VIEW_M3U8_CLASS = "com.lagradost.cloudstream3.actions.temp.ViewM3U8Action"
    private val RESULT_FRAGMENT_CLASSES = setOf(
        "com.lagradost.cloudstream3.ui.result.ResultFragmentPhone",
        "com.lagradost.cloudstream3.ui.result.ResultFragmentTv"
    )

    const val ID_MPV_INFINITY = "mpv_infinity"
    const val ID_MPVEX = "mpvex"
    const val ID_ONEDM = "onedm"

    enum class BuiltInOption(
        val prefKey: String,
        val title: String,
        val subtitle: String,
        val actionId: Int? = null
    ) {
        PLAY_IN_BROWSER(
            prefKey = "show_play_in_browser",
            title = "Play in Browser",
            subtitle = "Built-in browser playback option"
        ),
        PLAY_IN_M3U8(
            prefKey = "show_play_in_m3u8",
            title = "Play in m3u8 player",
            subtitle = "Built-in m3u8 playlist player option"
        ),
        AUTO_DOWNLOAD(
            prefKey = "show_auto_download",
            title = "Auto download",
            subtitle = "Automatic episode download option",
            actionId = ACTION_DOWNLOAD_EPISODE
        ),
        DOWNLOAD_MIRROR(
            prefKey = "show_download_mirror",
            title = "Download mirror",
            subtitle = "Mirror selection download option",
            actionId = ACTION_DOWNLOAD_MIRROR
        ),
        PLAY_IN_APP(
            prefKey = "show_play_in_app",
            title = "Play in app",
            subtitle = "CloudStream built-in player option",
            actionId = ACTION_PLAY_EPISODE_IN_PLAYER
        )
    }

    @Volatile
    private var isPluginActive = false
    private var isLifecycleRegistered = false
    private var appContext: Context? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hookedActivities = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    private var cachedPlayInBrowserAction: VideoClickAction? = null
    private var cachedViewM3U8Action: VideoClickAction? = null

    private val _selectPopupField: Field? by lazy {
        runCatching {
            ResultViewModel2::class.java.getDeclaredField("_selectPopup").apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    private val selectPopupField: Field? by lazy {
        runCatching {
            ResultViewModel2::class.java.getDeclaredField("selectPopup").apply {
                isAccessible = true
            }
        }.getOrNull()
    }

    val DEFAULT_PLAYERS = listOf(
        ExternalPlayerItem(
            id = ID_MPV_INFINITY,
            name = "Mpv Infinity",
            packageName = MpvInfinityAction.PKG_MAIN,
            activityName = MpvInfinityAction.ACTIVITY_NAME,
            isBuiltIn = true,
            isEnabled = true,
            slotIndex = 0
        ),
        ExternalPlayerItem(
            id = ID_MPVEX,
            name = "mpvEx",
            packageName = MpvExAction.PKG_PLAYSTORE,
            activityName = MpvExAction.DEFAULT_ACTIVITY_NAME,
            isBuiltIn = true,
            isEnabled = true,
            slotIndex = 1
        ),
        ExternalPlayerItem(
            id = ID_ONEDM,
            name = "1DM",
            packageName = OneDmAction.PKG_1DM_PLUS,
            activityName = OneDmAction.ACTIVITY_NAME,
            isBuiltIn = true,
            isEnabled = true,
            slotIndex = 2
        )
    )

    fun getPlayers(context: Context): List<ExternalPlayerItem> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_PLAYERS_JSON, null)
        if (json == null) {
            // First time initialization: store and return default players
            savePlayers(context, DEFAULT_PLAYERS)
            return DEFAULT_PLAYERS
        }
        return try {
            ExternalPlayerItem.fromJson(json)
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to parse players JSON, falling back to defaults", e)
            DEFAULT_PLAYERS
        }
    }

    fun savePlayers(context: Context, players: List<ExternalPlayerItem>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val json = ExternalPlayerItem.toJson(players)
        prefs.edit().putString(KEY_PLAYERS_JSON, json).apply()
    }

    fun addPlayer(context: Context, name: String, packageName: String, activityName: String? = null): ExternalPlayerItem {
        val current = getPlayers(context).toMutableList()
        val usedSlots = current.map { it.slotIndex }.toSet()
        val nextSlot = (0..19).firstOrNull { it !in usedSlots } ?: 0
        val newPlayer = ExternalPlayerItem(
            id = "custom_${System.currentTimeMillis()}_${(100..999).random()}",
            name = name.trim(),
            packageName = packageName.trim(),
            activityName = activityName?.trim()?.takeIf { it.isNotEmpty() },
            isBuiltIn = false,
            isEnabled = true,
            slotIndex = nextSlot
        )
        current.add(newPlayer)
        savePlayers(context, current)
        return newPlayer
    }

    fun removePlayer(context: Context, id: String) {
        val current = getPlayers(context).filterNot { it.id == id }
        savePlayers(context, current)
    }

    fun setPlayerEnabled(context: Context, id: String, enabled: Boolean) {
        val current = getPlayers(context).map {
            if (it.id == id) it.copy(isEnabled = enabled) else it
        }
        savePlayers(context, current)
    }

    fun restoreDefaults(context: Context) {
        savePlayers(context, DEFAULT_PLAYERS)
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        for (option in BuiltInOption.entries) {
            editor.putBoolean(option.prefKey, true)
        }
        editor.apply()
    }

    fun isBuiltInOptionEnabled(context: Context, option: BuiltInOption): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(option.prefKey, true)
    }

    fun setBuiltInOptionEnabled(context: Context, option: BuiltInOption, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(option.prefKey, enabled).apply()
    }

    fun getHiddenEpisodeActionIds(context: Context): Set<Int> {
        if (!isPluginActive) return emptySet()
        val hidden = HashSet<Int>(5)
        for (option in BuiltInOption.entries) {
            val id = option.actionId ?: continue
            if (!isBuiltInOptionEnabled(context, option)) {
                hidden.add(id)
            }
        }
        if (!isBuiltInOptionEnabled(context, BuiltInOption.PLAY_IN_BROWSER)) {
            resolvePlayInBrowserAction()?.let { action ->
                runCatching { VideoClickActionHolder.uniqueIdToId(action.uniqueId()) }
                    .getOrNull()
                    ?.let { hidden.add(it) }
            }
        }
        if (!isBuiltInOptionEnabled(context, BuiltInOption.PLAY_IN_M3U8)) {
            resolveViewM3U8Action()?.let { action ->
                runCatching { VideoClickActionHolder.uniqueIdToId(action.uniqueId()) }
                    .getOrNull()
                    ?.let { hidden.add(it) }
            }
        }
        return hidden
    }

    fun init(context: Context) {
        isPluginActive = true
        val app = resolveApplication(context)
        appContext = app ?: context.applicationContext ?: context

        if (app != null && !isLifecycleRegistered) {
            isLifecycleRegistered = true
            registerActivityCallbacks(app)
        }

        val hookNow = Runnable {
            resolveActivity(context)?.let { hookActivity(it) }
            runCatching { CommonActivity.activity }
                .getOrNull()
                ?.let { hookActivity(it) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hookNow.run()
        } else {
            mainHandler.post(hookNow)
        }
    }

    fun cleanup(plugin: Plugin) {
        isPluginActive = false
        try {
            val allActions = VideoClickActionHolder.allVideoClickActions
            synchronized(allActions) {
                removePluginActionsLocked(allActions, plugin.filename)
                restoreBuiltInVideoClickActionsLocked(allActions)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error cleaning up actions", e)
        }
    }

    fun isAppInstalled(context: Context, packageName: String): Boolean {
        if (packageName.isBlank()) return false
        val pm = context.packageManager
        when (packageName) {
            MpvInfinityAction.PKG_MAIN -> {
                for (pkg in listOf(MpvInfinityAction.PKG_MAIN, MpvInfinityAction.PKG_DEBUG)) {
                    try {
                        pm.getPackageInfo(pkg, 0)
                        return true
                    } catch (_: Throwable) {}
                }
            }
            MpvExAction.PKG_PLAYSTORE -> {
                for (pkg in listOf(
                    MpvExAction.PKG_PLAYSTORE,
                    MpvExAction.PKG_PLAYSTORE_DEBUG,
                    MpvExAction.PKG_GITHUB,
                    MpvExAction.PKG_GITHUB_PREVIEW,
                    MpvExAction.PKG_GITHUB_DEBUG
                )) {
                    try {
                        pm.getPackageInfo(pkg, 0)
                        return true
                    } catch (_: Throwable) {}
                }
            }
            OneDmAction.PKG_1DM_PLUS -> {
                for (pkg in listOf(OneDmAction.PKG_1DM_PLUS, OneDmAction.PKG_1DM_NORMAL, OneDmAction.PKG_1DM_LITE)) {
                    try {
                        pm.getPackageInfo(pkg, 0)
                        return true
                    } catch (_: Throwable) {}
                }
            }
            else -> {
                try {
                    pm.getPackageInfo(packageName, 0)
                    return true
                } catch (_: Throwable) {}
                try {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setPackage(packageName)
                        setDataAndType(Uri.parse("https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4"), "video/*")
                    }
                    return pm.queryIntentActivities(intent, 0).isNotEmpty()
                } catch (_: Throwable) {}
            }
        }
        return false
    }

    data class DetectedApp(
        val label: String,
        val packageName: String,
        val activityName: String?
    )

    fun scanInstalledVideoApps(context: Context): List<DetectedApp> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val results = mutableMapOf<String, DetectedApp>()

        // 1. Scan intent filter for video/*
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse("https://commondatastorage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4"), "video/*")
            }
            val resolves = pm.queryIntentActivities(intent, 0)
            for (res in resolves) {
                val pkg = res.activityInfo?.packageName ?: continue
                if (pkg == selfPkg || pkg == "android") continue
                val label = res.loadLabel(pm)?.toString() ?: pkg
                val act = res.activityInfo?.name
                results[pkg] = DetectedApp(label, pkg, act)
            }
        } catch (_: Throwable) {}

        // 2. Scan known popular players
        val knownPackages = listOf(
            "org.videolan.vlc" to "VLC",
            "com.mxtech.videoplayer.ad" to "MX Player",
            "com.mxtech.videoplayer.pro" to "MX Player Pro",
            "com.brouken.player" to "Just Player",
            "dev.anilbeesetti.nextplayer" to "Next Player",
            "org.courville.nova" to "Nova Video Player",
            "is.xyz.mpv" to "mpv-android",
            "app.infinity.mpvz" to "Mpv Infinity",
            "app.marlboroadvance.mpvex" to "mpvEx",
            "idm.internet.download.manager.plus" to "1DM+",
            "idm.internet.download.manager" to "1DM",
            "com.kmplayer" to "KMPlayer",
            "com.bubblesoft.android.bubbleupnp" to "BubbleUPnP"
        )
        for ((pkg, defaultLabel) in knownPackages) {
            if (results.containsKey(pkg)) continue
            try {
                val info = pm.getPackageInfo(pkg, 0)
                val appInfo = info.applicationInfo
                val label = if (appInfo != null) pm.getApplicationLabel(appInfo).toString() else defaultLabel
                results[pkg] = DetectedApp(label, pkg, null)
            } catch (_: Throwable) {}
        }

        return results.values.sortedBy { it.label }
    }

    fun createActionForPlayer(player: ExternalPlayerItem): VideoClickAction {
        return when (player.id) {
            ID_MPV_INFINITY -> MpvInfinityAction()
            ID_MPVEX -> MpvExAction()
            ID_ONEDM -> OneDmAction()
            else -> createCustomSlotAction(player.slotIndex, player)
        }
    }

    fun reloadActions(plugin: Plugin, context: Context) {
        val allActions = VideoClickActionHolder.allVideoClickActions
        var playerCount = 0
        try {
            val players = getPlayers(context).filter { it.isEnabled }
            playerCount = players.size
            synchronized(allActions) {
                removePluginActionsLocked(allActions, plugin.filename)

                // Register all active & enabled players from current preferences
                for (p in players) {
                    val action = createActionForPlayer(p)
                    plugin.registerVideoClickAction(action)
                }
            }
            Log.i(TAG, "Successfully synchronized $playerCount external player(s) in VideoClickActionHolder")
        } catch (e: Throwable) {
            Log.e(TAG, "Error reloading external player actions", e)
        }

        // Sync built-in VideoClickActions independently so built-in toggles always apply
        try {
            synchronized(allActions) {
                syncBuiltInVideoClickActionsLocked(allActions, context)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error syncing built-in VideoClickActions", e)
        }
    }

    private fun removePluginActionsLocked(
        allActions: MutableList<VideoClickAction>,
        pluginFilename: String?
    ) {
        val toRemove = allActions.filter { act ->
            (pluginFilename != null && act.sourcePlugin == pluginFilename) ||
                act is DynamicPlayerAction ||
                act is MpvInfinityAction ||
                act is MpvExAction ||
                act is OneDmAction
        }
        for (act in toRemove) {
            allActions.remove(act)
        }
    }

    private fun isPlayInBrowserAction(action: VideoClickAction): Boolean {
        return action === cachedPlayInBrowserAction ||
            action.javaClass.name == PLAY_IN_BROWSER_CLASS
    }

    private fun isViewM3U8Action(action: VideoClickAction): Boolean {
        return action === cachedViewM3U8Action ||
            action.javaClass.name == VIEW_M3U8_CLASS
    }

    private fun resolvePlayInBrowserAction(): VideoClickAction? {
        cachedPlayInBrowserAction?.let { return it }
        val found = runCatching {
            VideoClickActionHolder.allVideoClickActions.firstOrNull { isPlayInBrowserAction(it) }
        }.getOrNull() ?: runCatching { PlayInBrowserAction }.getOrNull()
        if (found != null) cachedPlayInBrowserAction = found
        return found
    }

    private fun resolveViewM3U8Action(): VideoClickAction? {
        cachedViewM3U8Action?.let { return it }
        val found = runCatching {
            VideoClickActionHolder.allVideoClickActions.firstOrNull { isViewM3U8Action(it) }
        }.getOrNull() ?: runCatching { ViewM3U8Action }.getOrNull()
        if (found != null) cachedViewM3U8Action = found
        return found
    }

    private fun syncBuiltInVideoClickActionsLocked(
        allActions: MutableList<VideoClickAction>,
        context: Context
    ) {
        syncSingleBuiltInActionLocked(
            allActions = allActions,
            enabled = isBuiltInOptionEnabled(context, BuiltInOption.PLAY_IN_BROWSER),
            resolver = ::resolvePlayInBrowserAction,
            matcher = ::isPlayInBrowserAction,
            preferredIndex = { 0 }
        )
        syncSingleBuiltInActionLocked(
            allActions = allActions,
            enabled = isBuiltInOptionEnabled(context, BuiltInOption.PLAY_IN_M3U8),
            resolver = ::resolveViewM3U8Action,
            matcher = ::isViewM3U8Action,
            preferredIndex = { actions -> computeM3u8InsertIndex(actions) }
        )
    }

    private fun restoreBuiltInVideoClickActionsLocked(allActions: MutableList<VideoClickAction>) {
        cachedPlayInBrowserAction?.let { browserAction ->
            if (allActions.none { isPlayInBrowserAction(it) }) {
                allActions.add(0, browserAction)
            }
        }
        cachedViewM3U8Action?.let { m3u8Action ->
            if (allActions.none { isViewM3U8Action(it) }) {
                allActions.add(computeM3u8InsertIndex(allActions), m3u8Action)
            }
        }
    }

    private inline fun syncSingleBuiltInActionLocked(
        allActions: MutableList<VideoClickAction>,
        enabled: Boolean,
        resolver: () -> VideoClickAction?,
        matcher: (VideoClickAction) -> Boolean,
        preferredIndex: (List<VideoClickAction>) -> Int
    ) {
        if (enabled) {
            val action = resolver() ?: return
            if (allActions.none(matcher)) {
                allActions.add(preferredIndex(allActions).coerceIn(0, allActions.size), action)
            }
        } else {
            // Capture reference before removing so it can be restored if toggled back on
            resolver()
            val matches = allActions.filter(matcher)
            for (match in matches) {
                allActions.remove(match)
            }
        }
    }

    private fun computeM3u8InsertIndex(allActions: List<VideoClickAction>): Int {
        val copyIdx = allActions.indexOfFirst {
            runCatching { it === CopyClipboardAction }.getOrDefault(false) ||
                it.javaClass.name == "com.lagradost.cloudstream3.actions.temp.CopyClipboardAction"
        }
        val browserIdx = allActions.indexOfFirst { isPlayInBrowserAction(it) }
        return when {
            copyIdx >= 0 -> copyIdx + 1
            browserIdx >= 0 -> browserIdx + 1
            else -> 0
        }.coerceIn(0, allActions.size)
    }

    private fun resolveApplication(context: Context): Application? {
        var cur: Context? = context
        while (cur != null) {
            if (cur is Application) return cur
            cur = (cur as? ContextWrapper)?.baseContext
        }
        return context.applicationContext as? Application
    }

    private fun resolveActivity(context: Context?): Activity? {
        var cur: Context? = context
        while (cur != null) {
            if (cur is Activity) return cur
            cur = (cur as? ContextWrapper)?.baseContext
        }
        return null
    }

    private fun registerActivityCallbacks(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (isPluginActive) hookActivity(activity)
            }

            override fun onActivityStarted(activity: Activity) {
                if (isPluginActive) hookActivity(activity)
            }

            override fun onActivityResumed(activity: Activity) {
                if (isPluginActive) hookActivity(activity)
            }

            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                hookedActivities.remove(activity)
            }
        })
    }

    private fun hookActivity(activity: Activity) {
        if (!isPluginActive || activity !is FragmentActivity) return
        if (hookedActivities.add(activity)) {
            activity.supportFragmentManager.registerFragmentLifecycleCallbacks(
                object : FragmentManager.FragmentLifecycleCallbacks() {
                    override fun onFragmentCreated(
                        fm: FragmentManager,
                        f: Fragment,
                        savedInstanceState: Bundle?
                    ) {
                        if (isPluginActive && isResultFragment(f)) {
                            wrapResultFragment(f)
                        }
                    }

                    override fun onFragmentViewCreated(
                        fm: FragmentManager,
                        f: Fragment,
                        v: android.view.View,
                        savedInstanceState: Bundle?
                    ) {
                        if (isPluginActive && isResultFragment(f)) {
                            wrapResultFragment(f)
                        }
                    }
                },
                true
            )
        }
        hookExistingFragments(activity.supportFragmentManager)
    }

    private fun hookExistingFragments(fm: FragmentManager) {
        if (!isPluginActive) return
        for (fragment in fm.fragments) {
            if (isResultFragment(fragment)) {
                wrapResultFragment(fragment)
            }
            if (fragment.isAdded) {
                runCatching { hookExistingFragments(fragment.childFragmentManager) }
            }
        }
    }

    private fun isResultFragment(fragment: Fragment): Boolean {
        return fragment is ResultFragmentPhone ||
            fragment is ResultFragmentTv ||
            fragment.javaClass.name in RESULT_FRAGMENT_CLASSES
    }

    private fun wrapResultFragment(fragment: Fragment) {
        if (!isPluginActive || !fragment.isAdded) return
        val ctx = appContext ?: fragment.context?.applicationContext ?: return
        runCatching {
            val vm = ViewModelProvider(fragment)[ResultViewModel2::class.java]
            wrapResultViewModel(vm, ctx)
        }.onFailure {
            Log.w(TAG, "Failed to hook ResultViewModel2 on ${fragment.javaClass.simpleName}", it)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun wrapResultViewModel(vm: ResultViewModel2, ctx: Context) {
        val mutField = _selectPopupField ?: return
        val pubField = selectPopupField ?: return
        val currentMutable = mutField.get(vm) as? MutableLiveData<SelectPopup?>
        if (currentMutable is FilteringSelectPopupLiveData) return

        val wrapper = FilteringSelectPopupLiveData(ctx.applicationContext ?: ctx)
        mutField.set(vm, wrapper)
        pubField.set(vm, wrapper)

        if (currentMutable != null) {
            val existingValue = currentMutable.value
            if (currentMutable.hasObservers()) {
                migrateObservers(currentMutable, wrapper)
            }
            if (existingValue != null) {
                wrapper.setValue(existingValue)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun migrateObservers(
        oldLiveData: MutableLiveData<SelectPopup?>,
        newLiveData: FilteringSelectPopupLiveData
    ) {
        runCatching {
            val observersField = LiveData::class.java.getDeclaredField("mObservers").apply {
                isAccessible = true
            }
            val safeMap = observersField.get(oldLiveData) as? Iterable<Map.Entry<*, *>> ?: return
            val collected = mutableListOf<Pair<LifecycleOwner, Observer<SelectPopup?>>>()
            for (entry in safeMap) {
                val observer = entry.key as? Observer<SelectPopup?> ?: continue
                val wrapperObj = entry.value ?: continue
                val ownerField = runCatching {
                    wrapperObj.javaClass.getDeclaredField("mOwner").apply { isAccessible = true }
                }.getOrNull() ?: continue
                val owner = ownerField.get(wrapperObj) as? LifecycleOwner ?: continue
                collected.add(owner to observer)
            }
            for ((owner, observer) in collected) {
                oldLiveData.removeObserver(observer)
                newLiveData.observe(owner, observer)
            }
        }
    }

    private class FilteringSelectPopupLiveData(
        private val appContext: Context
    ) : MutableLiveData<SelectPopup?>() {

        override fun postValue(value: SelectPopup?) {
            super.postValue(filterPopup(value))
        }

        override fun setValue(value: SelectPopup?) {
            super.setValue(filterPopup(value))
        }

        private fun filterPopup(value: SelectPopup?): SelectPopup? {
            if (!isPluginActive || value !is SelectPopup.SelectArray) return value
            val hiddenIds = getHiddenEpisodeActionIds(appContext)
            if (hiddenIds.isEmpty()) return value
            val filtered = value.options.filterNot { (_, id) -> id in hiddenIds }
            if (filtered.size == value.options.size || filtered.isEmpty()) return value
            return value.copy(value.text, filtered, value.callback)
        }
    }
}
