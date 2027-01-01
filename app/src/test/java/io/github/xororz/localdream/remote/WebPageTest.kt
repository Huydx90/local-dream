package io.github.xororz.localdream.remote

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebPageTest {
    /** JavaScript lets a later function of the same name silently replace the earlier one. */
    @Test
    fun noTwoFunctionsOfThePageShareAName() {
        val page = File("../docs/api_test.html").readText()
        val names = Regex("""^(?:async )?function\*? (\w+)""", RegexOption.MULTILINE).findAll(page).map { it.groupValues[1] }.toList()
        assertTrue(names.size > 50)
        assertEquals(emptySet<String>(), names.groupBy { it }.filterValues { it.size > 1 }.keys)
    }
}
