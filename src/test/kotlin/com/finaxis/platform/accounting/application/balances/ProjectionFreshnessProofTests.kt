package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import org.junit.jupiter.api.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import kotlin.test.assertEquals

/** The freshness step hands the configured lag bound to the store and returns what it measured. */
class ProjectionFreshnessProofTests {
    private val store =
        mock<ProjectionFreshnessStore> { on { measure(3) } doReturn ProjectionFreshness(7, 2, 5) }

    @Test
    fun `the configured lag bound is the store's and its numbers are returned unchanged`() {
        val proof =
            ProjectionFreshnessProof(store, AccountingProofSweepProperties(projectionLagDays = 3))

        assertEquals(ProjectionFreshness(7, 2, 5), proof.measure())
        verify(store).measure(3)
    }
}
