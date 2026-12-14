package com.sleeve.app.util

import com.sleeve.app.App
import com.sleeve.app.download.isLowRamProfile
import com.sleeve.app.download.ramInfo
import com.sleeve.app.util.PreferenceUtil.getBoolean
import com.sleeve.app.util.PreferenceUtil.getInt
import com.sleeve.app.util.PreferenceUtil.getString
import com.sleeve.app.util.PreferenceUtil.updateString

/**
 * Download speed as the user picks it. Fast runs the transfer ladder and drops to plain yt-dlp
 * on its own when a faster engine fails; Compatible runs yt-dlp alone.
 */
enum class SpeedMode {
    Fast,
    Compatible;

    companion object {
        fun current(): SpeedMode =
            resolve(
                saved = DOWNLOAD_SPEED.getString(),
                ghostSaved =
                    if (PreferenceUtil.containsKey(GHOST_ENGINE)) GHOST_ENGINE.getBoolean() else null,
            )

        /**
         * Before this switch existed the engine had its own toggle; someone who turned it off
         * keeps yt-dlp only, everyone else gets Fast.
         */
        internal fun resolve(saved: String, ghostSaved: Boolean?): SpeedMode =
            entries.firstOrNull { it.name == saved }
                ?: if (ghostSaved == false) Compatible else Fast

        fun save(mode: SpeedMode) {
            DOWNLOAD_SPEED.updateString(mode.name)
        }

        /** Parts per file in Fast: fewer on a low-RAM phone or a metered network. */
        internal fun fastParts(lowRam: Boolean, metered: Boolean): Int =
            if (lowRam || metered) 4 else 8

        /** Fast sizes itself unless the user set a count under Advanced; Compatible keeps the count. */
        internal fun parts(mode: SpeedMode, stored: Int, userSet: Boolean, lowRam: Boolean, metered: Boolean): Int =
            if (mode == Compatible || userSet) stored else fastParts(lowRam, metered)

        /**
         * Whether the saved part count is the user's own. Before Auto existed, any count other than
         * the default 8 was one they picked, so it stays theirs.
         */
        internal fun userSetParts(autoSaved: Boolean?, storedSaved: Int?): Boolean =
            autoSaved?.not() ?: (storedSaved != null && storedSaved != DEFAULT_PARTS)

        fun partsAreUserSet(): Boolean =
            userSetParts(
                autoSaved = if (PreferenceUtil.containsKey(PARTS_AUTO)) PARTS_AUTO.getBoolean() else null,
                storedSaved = if (PreferenceUtil.containsKey(CONCURRENT)) CONCURRENT.getInt() else null,
            )

        fun concurrentFragments(stored: Int): Int =
            parts(current(), stored, partsAreUserSet(), isLowRam(), isMetered())

        /** aria2c is a speed engine: Compatible means yt-dlp alone. */
        internal fun aria2Allowed(mode: SpeedMode, saved: Boolean): Boolean = saved && mode == Fast

        private const val DEFAULT_PARTS = 8

        private fun isLowRam(): Boolean =
            runCatching {
                    val ram = App.context.ramInfo() ?: return false
                    isLowRamProfile(ram.totalBytes, ram.isLowRamDevice)
                }
                .getOrDefault(false)

        private fun isMetered(): Boolean =
            NetworkPolicy.isMetered(App.connectivityManager)
    }
}
