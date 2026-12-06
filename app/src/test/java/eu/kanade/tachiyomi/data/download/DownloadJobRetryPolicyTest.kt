package eu.kanade.tachiyomi.data.download

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DownloadJobRetryPolicyTest {
    @Test
    fun `incomplete queue remains retryable beyond the former retry cutoff`() {
        assertTrue(DownloadJob.shouldRetryIncompleteQueue(incomplete = true, runAttemptCount = 5))
        assertTrue(DownloadJob.shouldRetryIncompleteQueue(incomplete = true, runAttemptCount = 100))
    }

    @Test
    fun `completed queue can finish after any number of attempts`() {
        assertFalse(DownloadJob.shouldRetryIncompleteQueue(incomplete = false, runAttemptCount = 100))
    }
}
