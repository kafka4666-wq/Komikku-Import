package eu.kanade.tachiyomi.ui.more

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BookRepairRulesTest {
    @Test
    fun `book with cover and complete data is left alone`() {
        assertFalse(
            BookRepairRules.needsRepair(
                hasCoverUrl = true,
                title = "Complete title",
                url = "/book/1",
                initialized = true,
                hasSourceDetails = true,
            ),
        )
    }

    @Test
    fun `missing cover is a repair candidate even when other data is complete`() {
        assertTrue(
            BookRepairRules.needsRepair(
                hasCoverUrl = false,
                title = "Complete title",
                url = "/book/1",
                initialized = true,
                hasSourceDetails = true,
            ),
        )
        assertEquals(
            "missing cover",
            BookRepairRules.issue(
                hasCoverUrl = false,
                title = "Complete title",
                url = "/book/1",
                initialized = true,
                hasSourceDetails = true,
            ),
        )
    }

    @Test
    fun `incomplete data is a candidate even when a cover is present`() {
        assertTrue(
            BookRepairRules.needsRepair(
                hasCoverUrl = true,
                title = "",
                url = "/book/1",
                initialized = true,
                hasSourceDetails = true,
            ),
        )
        assertEquals(
            "incomplete data",
            BookRepairRules.issue(
                hasCoverUrl = true,
                title = "",
                url = "/book/1",
                initialized = true,
                hasSourceDetails = true,
            ),
        )
    }

    @Test
    fun `uninitialized book with no source details is incomplete`() {
        assertTrue(
            BookRepairRules.needsRepair(
                hasCoverUrl = true,
                title = "Some title",
                url = "/book/1",
                initialized = false,
                hasSourceDetails = false,
            ),
        )
    }

    @Test
    fun `uninitialized book with populated source data is not refreshed`() {
        assertFalse(
            BookRepairRules.needsRepair(
                hasCoverUrl = true,
                title = "Some title",
                url = "/book/1",
                initialized = false,
                hasSourceDetails = true,
            ),
        )
    }
}
