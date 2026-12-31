package io.github.xororz.localdream.remote

import org.json.JSONObject

/**
 * Transport-neutral API contract for the audio engines.
 *
 * The Ktor CIO server owns HTTP, request limits, CORS and streaming. This
 * interface keeps Parakeet/Kokoro inference independent from the transport.
 */
interface AudioHostHandler {
    fun health(): JSONObject
    fun models(): JSONObject
    fun download(modelId: String): JSONObject
    fun load(modelId: String): JSONObject
    fun unload(modelId: String): JSONObject
    fun transcribe(samples: FloatArray): JSONObject
    fun transcribeStream(samples: FloatArray, emit: (String, JSONObject) -> Unit): JSONObject
    fun synthesize(request: JSONObject): ByteArray
    fun synthesizeStream(request: JSONObject, emit: (String, JSONObject) -> Unit): JSONObject
}
