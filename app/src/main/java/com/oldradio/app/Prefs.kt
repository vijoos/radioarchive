package com.oldradio.app

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.oldradio.app.data.Channel

/**
 * Tiny wrapper over the app's default SharedPreferences so the rest of the
 * code never touches raw keys.  (Uses only androidx.preference, which is
 * already a dependency — no DataStore needed.)
 */
class Prefs private constructor(private val sp: SharedPreferences) {

    companion object {
        private const val KEY_LAST_CHANNEL = "last_channel"
        private const val KEY_HIDDEN_SERIES = "hidden_series"

        @Volatile
        private var instance: Prefs? = null

        fun get(context: Context): Prefs =
            instance ?: synchronized(this) {
                instance ?: Prefs(
                    PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
                ).also { instance = it }
            }
    }

    /** id of the station that was tuned when the app last closed. */
    var lastChannelId: String?
        get() = sp.getString(KEY_LAST_CHANNEL, null)
        set(value) = sp.edit().putString(KEY_LAST_CHANNEL, value).apply()

    /** Series the user chose to hide, permanently. */
    fun hiddenSeries(): Set<String> {
        val raw = sp.getString(KEY_HIDDEN_SERIES, "") ?: ""
        return raw.split('\u0001').filter { it.isNotBlank() }.toSet()
    }

    fun hideSeries(name: String) {
        val current = hiddenSeries().toMutableSet()
        current += name
        sp.edit()
            .putString(KEY_HIDDEN_SERIES, current.joinToString("\u0001"))
            .apply()
    }

    fun unhideAll() {
        sp.edit().remove(KEY_HIDDEN_SERIES).apply()
    }

    fun resolveLastChannel(channels: List<Channel>): Channel? {
        if (channels.isEmpty()) return null
        return channels.firstOrNull { it.id == lastChannelId } ?: channels.first()
    }
}
