package io.github.xororz.localdream.audio

import java.util.concurrent.ConcurrentHashMap

/**
 * Tracks loaded audio runtimes so storage migration and model replacement
 * cannot move or overwrite a bundle while MediaPipe is using it.
 */
object AudioRuntimeRegistry {
    private val loadedEngines = ConcurrentHashMap.newKeySet<String>()

    val isBusy: Boolean
        get() = loadedEngines.isNotEmpty()

    fun setLoaded(engineId: String, loaded: Boolean) {
        if (loaded) {
            loadedEngines.add(engineId)
        } else {
            loadedEngines.remove(engineId)
        }
    }

    fun loadedEngineIds(): Set<String> = loadedEngines.toSet()
}
