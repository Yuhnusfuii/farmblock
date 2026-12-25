package com.farmblock.bot

import android.content.Context
import com.farmblock.bot.service.BotEngine
import com.farmblock.bot.vision.GridSpec

/** Persistent user settings (SharedPreferences). */
class BotSettings(context: Context) : BotEngine.Tuning {
    private val prefs = context.applicationContext.getSharedPreferences("bot_settings", Context.MODE_PRIVATE)

    override var gridSpec: GridSpec
        get() = GridSpec.parse(prefs.getString(KEY_GRID, GridSpec.AUTO.toString()))
        set(v) = prefs.edit().putString(KEY_GRID, v.toString()).apply()

    /** Duration of one drag gesture in ms. */
    override var dragDurationMs: Long
        get() = prefs.getLong(KEY_DRAG, DEFAULT_DRAG_MS)
        set(v) = prefs.edit().putLong(KEY_DRAG, v).apply()

    /** Pause between consecutive moves in ms (lets the game animation finish). */
    override var stepDelayMs: Long
        get() = prefs.getLong(KEY_DELAY, DEFAULT_DELAY_MS)
        set(v) = prefs.edit().putLong(KEY_DELAY, v).apply()

    var debugOverlay: Boolean
        get() = prefs.getBoolean(KEY_DEBUG, true)
        set(v) = prefs.edit().putBoolean(KEY_DEBUG, v).apply()

    companion object {
        const val DEFAULT_DRAG_MS = 250L
        const val DEFAULT_DELAY_MS = 150L
        // "grid" was the key up to v1.0.4; a size picked there for one level broke the next one, so the
        // key was renamed to start everyone on Auto.
        private const val KEY_GRID = "grid_v2"
        private const val KEY_DRAG = "drag_ms_v2"
        private const val KEY_DELAY = "delay_ms_v2"
        private const val KEY_DEBUG = "debug_overlay"

        /** Options shown in the UI ("cols x rows"). Level 9 of the reference is 7x8. */
        val GRID_OPTIONS = listOf("Auto", "6x6", "5x5", "7x7", "8x8", "7x8")
    }
}
