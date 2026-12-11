package com.simklautosync

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SimklAutoSyncSettingsDialog {

    private fun dp(ctx: Context, value: Int): Int {
        return (value * ctx.resources.displayMetrics.density).toInt()
    }

    private fun roundedDrawable(
        ctx: Context,
        bgColor: Int,
        radiusDp: Int = 12,
        strokeColor: Int = 0,
        strokeWidthDp: Int = 0
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(bgColor)
            cornerRadius = radiusDp * ctx.resources.displayMetrics.density
            if (strokeWidthDp > 0) {
                setStroke((strokeWidthDp * ctx.resources.displayMetrics.density).toInt(), strokeColor)
            }
        }
    }

    fun show(ctx: Context) {
        val rootLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 20), dp(ctx, 18), dp(ctx, 20), dp(ctx, 16))
            background = roundedDrawable(
                ctx,
                Color.parseColor("#11161F"),
                16,
                Color.parseColor("#243042"),
                1
            )
        }

        // Header
        val titleView = TextView(ctx).apply {
            text = "Simkl Auto Sync"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        rootLayout.addView(titleView)

        val subtitleView = TextView(ctx).apply {
            text = "Automatic watch history & live scrobbling"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(ctx, 2), 0, dp(ctx, 12))
        }
        rootLayout.addView(subtitleView)

        // Simkl Account Status Banner
        val accountName = SimklApiClient.getAccountDisplayName()
        val statusCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
            background = roundedDrawable(
                ctx,
                if (accountName != null) Color.parseColor("#102A1E") else Color.parseColor("#2C181A"),
                10,
                if (accountName != null) Color.parseColor("#1E6F43") else Color.parseColor("#7F2F35"),
                1
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 12) }
        }
        val statusTitle = TextView(ctx).apply {
            text = if (accountName != null) "Simkl Connected ($accountName)" else "Simkl Not Logged In"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (accountName != null) Color.parseColor("#4ADE80") else Color.parseColor("#FCA5A5"))
        }
        val statusHint = TextView(ctx).apply {
            text = if (accountName != null) {
                "Using your CloudStream Simkl account token"
            } else {
                "Log into Simkl in CloudStream Settings -> Accounts"
            }
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(ctx, 2), 0, 0)
        }
        statusCard.addView(statusTitle)
        statusCard.addView(statusHint)
        rootLayout.addView(statusCard)

        val scrollContent = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun addToggle(
            title: String,
            subtitle: String,
            initial: Boolean,
            onChanged: (Boolean) -> Unit
        ) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
                background = roundedDrawable(ctx, Color.parseColor("#19212E"), 10)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(ctx, 8) }
            }

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(ctx, 10)
                }
            }
            textCol.addView(TextView(ctx).apply {
                text = title
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
            })
            textCol.addView(TextView(ctx).apply {
                text = subtitle
                textSize = 11f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, dp(ctx, 2), 0, 0)
            })

            val toggle = Switch(ctx).apply {
                isChecked = initial
                setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
            }

            row.addView(textCol)
            row.addView(toggle)
            row.setOnClickListener { toggle.toggle() }
            scrollContent.addView(row)
        }

        addToggle(
            title = "Enable Auto-Sync",
            subtitle = "Automatically send watch history to Simkl",
            initial = SimklSyncPrefs.isEnabled(ctx)
        ) { SimklSyncPrefs.setEnabled(ctx, it) }

        addToggle(
            title = "Sync Movies",
            subtitle = "Mark movies watched in Simkl history at threshold",
            initial = SimklSyncPrefs.isSyncMoviesEnabled(ctx)
        ) { SimklSyncPrefs.setSyncMoviesEnabled(ctx, it) }

        addToggle(
            title = "Sync Series & Anime",
            subtitle = "Sync exact Season + Episode (supports out-of-order)",
            initial = SimklSyncPrefs.isSyncSeriesEnabled(ctx)
        ) { SimklSyncPrefs.setSyncSeriesEnabled(ctx, it) }

        addToggle(
            title = "Live Scrobbling",
            subtitle = "Send start/pause/stop updates for built-in player",
            initial = SimklSyncPrefs.isLiveScrobbleEnabled(ctx)
        ) { SimklSyncPrefs.setLiveScrobbleEnabled(ctx, it) }

        addToggle(
            title = "External Player Sync",
            subtitle = "Sync when external player returns playback position",
            initial = SimklSyncPrefs.isExternalSyncEnabled(ctx)
        ) { SimklSyncPrefs.setExternalSyncEnabled(ctx, it) }

        addToggle(
            title = "Title + Year Search Fallback",
            subtitle = "Match Simkl IDs by title for extensions without IMDb/TMDb IDs",
            initial = SimklSyncPrefs.isTitleFallbackEnabled(ctx)
        ) { SimklSyncPrefs.setTitleFallbackEnabled(ctx, it) }

        addToggle(
            title = "Show Sync Toast",
            subtitle = "Display brief confirmation when an item is synced",
            initial = SimklSyncPrefs.isShowToastEnabled(ctx)
        ) { SimklSyncPrefs.setShowToastEnabled(ctx, it) }

        // Watch Completion Threshold Selector
        val thresholdCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
            background = roundedDrawable(ctx, Color.parseColor("#19212E"), 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 10) }
        }
        thresholdCard.addView(TextView(ctx).apply {
            text = "Watch Threshold"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        thresholdCard.addView(TextView(ctx).apply {
            text = "Minimum progress before marking watched on Simkl"
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(ctx, 2), 0, dp(ctx, 8))
        })

        val chipsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chipViews = LinkedHashMap<Int, TextView>()
        var selectedPct = SimklSyncPrefs.getThresholdPercent(ctx)

        fun refreshChips() {
            for ((pct, view) in chipViews) {
                val active = pct == selectedPct
                view.background = roundedDrawable(
                    ctx,
                    if (active) Color.parseColor("#2563EB") else Color.parseColor("#242F42"),
                    8
                )
                view.setTextColor(if (active) Color.WHITE else Color.parseColor("#CBD5E1"))
            }
        }

        for (pct in SimklSyncPrefs.THRESHOLD_OPTIONS) {
            val chip = TextView(ctx).apply {
                text = "$pct%"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(ctx, 5)
                }
                setOnClickListener {
                    selectedPct = pct
                    SimklSyncPrefs.setThresholdPercent(ctx, pct)
                    refreshChips()
                }
            }
            chipViews[pct] = chip
            chipsRow.addView(chip)
        }
        refreshChips()
        thresholdCard.addView(chipsRow)
        scrollContent.addView(thresholdCard)

        // Pending Queue & Recent Activity Section
        val logsHeader = TextView(ctx).apply {
            val pendingCount = SimklSyncPrefs.getPendingQueue(ctx).size
            text = if (pendingCount > 0) "Recent Sync Activity ($pendingCount pending)" else "Recent Sync Activity"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(ctx, 4), 0, dp(ctx, 6))
        }
        scrollContent.addView(logsHeader)

        val logsContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
            background = roundedDrawable(ctx, Color.parseColor("#151C27"), 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 10) }
        }

        fun populateLogs() {
            logsContainer.removeAllViews()
            val pendingCount = SimklSyncPrefs.getPendingQueue(ctx).size
            logsHeader.text = if (pendingCount > 0) "Recent Sync Activity ($pendingCount pending)" else "Recent Sync Activity"
            val logs = SimklSyncPrefs.getRecentLogs(ctx).take(8)
            if (logs.isEmpty()) {
                logsContainer.addView(TextView(ctx).apply {
                    text = "No auto-sync events yet. Watch a movie or episode from any Simkl-supported extension."
                    textSize = 11f
                    setTextColor(Color.parseColor("#64748B"))
                })
            } else {
                val timeFmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
                for (entry in logs) {
                    logsContainer.addView(TextView(ctx).apply {
                        text = "${entry.label}  •  ${entry.status} (${timeFmt.format(Date(entry.timestampMs))})"
                        textSize = 11f
                        setTextColor(Color.parseColor("#CBD5E1"))
                        setPadding(0, dp(ctx, 2), 0, dp(ctx, 2))
                    })
                }
            }
        }
        populateLogs()
        scrollContent.addView(logsContainer)

        val scrollView = ScrollView(ctx).apply {
            addView(scrollContent)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        rootLayout.addView(scrollView)

        // Action Buttons Row
        val actionsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(ctx, 10), 0, 0)
        }

        val retryBtn = TextView(ctx).apply {
            text = "Sync Pending"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#93C5FD"))
            background = roundedDrawable(ctx, Color.parseColor("#1E293B"), 8)
            setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(ctx, 8) }
            setOnClickListener {
                SimklAutoSyncManager.flushPendingQueueAsync { synced, remaining ->
                    populateLogs()
                    Toast.makeText(
                        ctx,
                        "Synced $synced item(s), $remaining pending",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        val clearBtn = TextView(ctx).apply {
            text = "Clear Cache"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FCA5A5"))
            background = roundedDrawable(ctx, Color.parseColor("#2A1B20"), 8)
            setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(ctx, 8) }
            setOnClickListener {
                SimklSyncPrefs.clearHistoryAndCache(ctx)
                SimklApiClient.clearSessionCaches()
                populateLogs()
                Toast.makeText(ctx, "Simkl sync cache cleared", Toast.LENGTH_SHORT).show()
            }
        }

        var dialog: AlertDialog? = null
        val closeBtn = TextView(ctx).apply {
            text = "Done"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundedDrawable(ctx, Color.parseColor("#2563EB"), 8)
            setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), dp(ctx, 8))
            setOnClickListener { dialog?.dismiss() }
        }

        actionsRow.addView(retryBtn)
        actionsRow.addView(clearBtn)
        actionsRow.addView(closeBtn)
        rootLayout.addView(actionsRow)

        dialog = AlertDialog.Builder(ctx)
            .setView(rootLayout)
            .create()
            .apply {
                window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                show()
            }
    }
}
