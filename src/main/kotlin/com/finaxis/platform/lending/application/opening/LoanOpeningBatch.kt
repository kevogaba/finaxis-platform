package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.lending.application.CreatedRecord
import java.util.UUID

/** The opening batch of accounting that holds old loans, as lending's audit rows name it. */
data class LoanOpeningBatch(
    override val organisationId: UUID,
    override val id: UUID,
) : CreatedRecord {
    override val resourceType = "OPENING_BALANCE_BATCH"

    override fun auditFacts(): Map<String, Any> = emptyMap()

    /** How a posting names its batch. */
    companion object {
        /** The batch of [posting]. */
        fun of(posting: OpeningDetailPosting) =
            LoanOpeningBatch(posting.organisationId, posting.batchId)
    }
}
