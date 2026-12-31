package io.github.xororz.localdream.audio

/** Prepares text for the speech engine. */
internal object SpeechText {
    /**
     * Drops what is never read aloud and would only trouble the native text
     * front end: emoji and other characters outside the basic plane, and
     * control characters. Line breaks stay, as they end sentences.
     */
    fun clean(text: String): String = text
        .filter { !it.isSurrogate() && (it == '\n' || !it.isISOControl()) }
        .trim()

    /** The engine makes a short noise for text without a single word, instead of failing. */
    fun isSpeakable(text: String): Boolean = text.any { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
}
