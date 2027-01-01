package io.github.xororz.localdream.data

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * How fast the models work on this device: one line per finished run, kept
 * over restarts for the charts of the web page. Holds figures only, nothing of
 * what was written, said or drawn.
 */
class RunStats(private val file: File) {
    enum class Type { IMAGE, TTS, ASR, PHONEMES }

    /**
     * [amount] is how much was done in [ms]: steps of an image or a video,
     * seconds of sound for speech. [stepMs] is the time of a usual step.
     */
    data class Run(
        val at: Long,
        val type: Type,
        val model: String,
        val ms: Long,
        val amount: Double,
        val stepMs: Long = 0,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("at", at)
            .put("type", type.name.lowercase())
            .put("model", model)
            .put("ms", ms)
            .put("amount", Math.round(amount * 100) / 100.0)
            .put("step_ms", stepMs)
    }

    private val writer = Executors.newSingleThreadExecutor { Thread(it, "run-stats").apply { isDaemon = true } }
    private val runs: ArrayDeque<Run> by lazy { ArrayDeque(read()) }

    fun all(): List<Run> = synchronized(this) { runs.toList() }

    fun add(run: Run) {
        // Never the caller's problem: a run that worked must not fail for its figures.
        writer.execute {
            runCatching {
                val full = synchronized(this) {
                    runs.addLast(run)
                    if (runs.size > MAX_RUNS + SPARE) {
                        while (runs.size > MAX_RUNS) runs.removeFirst()
                        runs.toList()
                    } else {
                        null
                    }
                }
                if (full == null) {
                    file.appendText("${run.toJson()}\n")
                } else {
                    file.writeText(full.joinToString("") { "${it.toJson()}\n" })
                }
            }.onFailure { Log.w(TAG, "run not recorded", it) }
        }
    }

    // A line cut off when the app was killed is skipped.
    private fun read(): List<Run> = runCatching { file.readLines() }.getOrDefault(emptyList()).mapNotNull { line ->
        runCatching {
            val json = JSONObject(line)
            Run(
                json.getLong("at"),
                Type.valueOf(json.getString("type").uppercase()),
                json.getString("model"),
                json.getLong("ms"),
                json.getDouble("amount"),
                json.optLong("step_ms"),
            )
        }.getOrNull()
    }.takeLast(MAX_RUNS)

    companion object {
        private const val TAG = "RunStats"
        const val MAX_RUNS = 1000
        private const val SPARE = 200

        @Volatile
        private var instance: RunStats? = null

        fun getInstance(context: Context): RunStats = instance ?: synchronized(this) {
            instance ?: RunStats(File(context.applicationContext.filesDir, "run_stats.jsonl")).also { instance = it }
        }

        /** The usual time between two of [times], so that the slow first step does not count. */
        fun usualStep(times: List<Long>): Long = times.zipWithNext { a, b -> b - a }.sorted().let { it.getOrElse(it.size / 2) { 0 } }
    }
}

/** Free memory and heat over the last hour of host mode. */
object DeviceLoad {
    const val INTERVAL_MS = 10_000L
    private const val MAX_SAMPLES = 360

    data class Sample(val at: Long, val freeBytes: Long, val temperature: Double?, val battery: Int?)

    private val samples = ArrayDeque<Sample>()

    fun sample(context: Context) {
        val memory = memory(context)
        val battery = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val tenths = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val now = Sample(
            System.currentTimeMillis(),
            memory.availMem,
            (tenths / 10.0).takeIf { tenths > 0 },
            (level * 100 / scale).takeIf { level >= 0 && scale > 0 },
        )
        synchronized(samples) {
            samples.addLast(now)
            while (samples.size > MAX_SAMPLES) samples.removeFirst()
        }
    }

    fun totalMemory(context: Context): Long = memory(context).totalMem

    fun toJson(): JSONArray = JSONArray(
        synchronized(samples) { samples.toList() }.map {
            JSONObject()
                .put("at", it.at)
                .put("free", it.freeBytes)
                .put("temperature", it.temperature ?: JSONObject.NULL)
                .put("battery", it.battery ?: JSONObject.NULL)
        },
    )

    private fun memory(context: Context) = ActivityManager.MemoryInfo().also {
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
    }
}
