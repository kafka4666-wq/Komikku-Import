package eu.kanade.tachiyomi.ui.more

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BookRepairCheckpointTest {
    @Test
    fun `outcome checkpoint round trips success and sanitized failure messages`() {
        val success = BookRepairOutcome(succeeded = true, message = "Repaired")
        val failure = BookRepairOutcome(succeeded = false, message = "Socket\treset\nwhile fetching")

        assertEquals(41L to success, BookRepairCheckpoint.decode(BookRepairCheckpoint.encode(41L, success)))
        assertEquals(
            99L to BookRepairOutcome(false, "Socket reset while fetching"),
            BookRepairCheckpoint.decode(BookRepairCheckpoint.encode(99L, failure)),
        )
    }

    @Test
    fun `malformed or incomplete checkpoint rows are ignored`() {
        assertNull(BookRepairCheckpoint.decode("not-an-id\tOK\tignored"))
        assertNull(BookRepairCheckpoint.decode("42\tUNKNOWN\tignored"))
        assertNull(BookRepairCheckpoint.decode("43"))
    }

    @Test
    fun `completed outcomes are skipped while interrupted IDs remain pending`() {
        val outcomes = mapOf(
            10L to BookRepairOutcome(true, "Repaired"),
            12L to BookRepairOutcome(false, "Source unavailable"),
        )

        assertEquals(listOf(11L, 13L), BookRepairCheckpoint.pendingIds(listOf(10L, 11L, 12L, 13L), outcomes))
    }
}
