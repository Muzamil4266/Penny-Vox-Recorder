package com.voicegate

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private const val NAME = "voicegate_prefs"
    const val KEY_CODEC = "codec"                 // "wav" | "aac"
    const val KEY_BITRATE = "bitrate_kbps"
    const val KEY_DND = "dnd_while_recording"
    const val KEY_SENS = "sensitivity"            // 0 strict .. 100 sensitive
    const val KEY_DND_PREV = "dnd_prev_filter"    // saved filter to restore, -1 = none
    const val KEY_KNOWN = "known_recordings"      // uris of every recording this app exported
    const val KEY_SETUP = "setup_asked"
    const val KEY_DND_ASKED = "dnd_asked"
    const val KEY_SUP_PREV = "dnd_prev_suppressed"  // saved visual-effects mask, -1 = none
    const val KEY_WANT = "want_running"           // true while user wants recording on: restart after kill

    // ---- defaults
    const val DEF_CODEC = "aac"
    const val DEF_BITRATE = 64
    const val DEF_DND = true
    const val DEF_SENS = 50

    private fun sp(c: Context): SharedPreferences =
        c.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** "mp3" legacy value -> aac. MediaCodec has no MP3 encoder. */
    fun codec(c: Context): String {
        val v = sp(c).getString(KEY_CODEC, DEF_CODEC)
        return if (v == "wav") "wav" else "aac"
    }

    fun bitrateKbps(c: Context): Int = sp(c).getInt(KEY_BITRATE, DEF_BITRATE)
    fun dndWhileRecording(c: Context): Boolean = sp(c).getBoolean(KEY_DND, DEF_DND)
    fun sensitivity(c: Context): Int = sp(c).getInt(KEY_SENS, DEF_SENS)
    fun dndPrev(c: Context): Int = sp(c).getInt(KEY_DND_PREV, -1)
    fun suppressedPrev(c: Context): Int = sp(c).getInt(KEY_SUP_PREV, -1)
    fun setSuppressedPrev(c: Context, v: Int) = sp(c).edit().putInt(KEY_SUP_PREV, v).apply()
    fun want(c: Context): Boolean = sp(c).getBoolean(KEY_WANT, false)
    fun setWant(c: Context, v: Boolean) = sp(c).edit().putBoolean(KEY_WANT, v).apply()
    fun setupAsked(c: Context): Boolean = sp(c).getBoolean(KEY_SETUP, false)
    fun dndAsked(c: Context): Boolean = sp(c).getBoolean(KEY_DND_ASKED, false)

    fun setCodec(c: Context, v: String) = sp(c).edit().putString(KEY_CODEC, v).apply()
    fun setBitrate(c: Context, v: Int) = sp(c).edit().putInt(KEY_BITRATE, v).apply()
    fun setDndWhileRecording(c: Context, v: Boolean) = sp(c).edit().putBoolean(KEY_DND, v).apply()
    fun setSensitivity(c: Context, v: Int) = sp(c).edit().putInt(KEY_SENS, v).apply()
    fun setDndPrev(c: Context, v: Int) = sp(c).edit().putInt(KEY_DND_PREV, v).apply()
    fun setSetupAsked(c: Context, v: Boolean) = sp(c).edit().putBoolean(KEY_SETUP, v).apply()
    fun setDndAsked(c: Context, v: Boolean) = sp(c).edit().putBoolean(KEY_DND_ASKED, v).apply()

    fun resetDefaults(c: Context) {
        sp(c).edit()
            .putString(KEY_CODEC, DEF_CODEC)
            .putInt(KEY_BITRATE, DEF_BITRATE)
            .putBoolean(KEY_DND, DEF_DND)
            .putInt(KEY_SENS, DEF_SENS)
            .apply()
    }

    // ---- recording registry: app remembers every recording even if moved / renamed
    @Synchronized fun known(c: Context): Set<String> =
        HashSet(sp(c).getStringSet(KEY_KNOWN, emptySet()) ?: emptySet())

    @Synchronized fun addKnown(c: Context, uri: String) {
        val s = known(c).toMutableSet(); s.add(uri)
        sp(c).edit().putStringSet(KEY_KNOWN, s).apply()
    }

    @Synchronized fun removeKnown(c: Context, uri: String) {
        val s = known(c).toMutableSet(); s.remove(uri)
        sp(c).edit().putStringSet(KEY_KNOWN, s).apply()
    }
}
