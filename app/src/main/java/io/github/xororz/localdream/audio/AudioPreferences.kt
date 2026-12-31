package io.github.xororz.localdream.audio

import android.content.Context
import androidx.core.content.edit

object AudioPreferences {
    private const val KEY_VOICE = "tts_voice"

    private fun prefs(context: Context) = context.getSharedPreferences("audio_prefs", Context.MODE_PRIVATE)

    /** The voice used when a request does not name one. */
    fun defaultVoice(context: Context): String =
        prefs(context).getString(KEY_VOICE, null) ?: KokoroRuntime.DEFAULT_VOICE

    fun setDefaultVoice(context: Context, voice: String) = prefs(context).edit { putString(KEY_VOICE, voice) }
}
