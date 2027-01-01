package io.github.xororz.localdream

import io.github.xororz.localdream.data.RunStats
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunStatsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun run(at: Long) = RunStats.Run(at, RunStats.Type.TTS, "kokoro", 900, 1.5)

    private fun waitFor(file: File, lines: Int) {
        for (i in 1..200) {
            if (file.exists() && file.readLines().size == lines) return
            Thread.sleep(20)
        }
        assertEquals(lines, file.readLines().size)
    }

    @Test
    fun keepsTheLatestRunsOverARestart() {
        val file = File(folder.root, "runs")
        val stats = RunStats(file)
        for (at in 1L..1201L) stats.add(run(at))
        // Shortened once, when it had grown by a fifth.
        waitFor(file, RunStats.MAX_RUNS)
        file.appendText("{\"at\": 12")
        val again = RunStats(file).all()
        assertEquals(RunStats.MAX_RUNS, again.size)
        assertEquals(run(1201), again.last())
    }

    @Test
    fun theSlowFirstStepDoesNotCount() {
        assertEquals(600, RunStats.usualStep(listOf(0, 4000, 4600, 5200, 5800)))
        assertEquals(0, RunStats.usualStep(listOf(5)))
    }
}
