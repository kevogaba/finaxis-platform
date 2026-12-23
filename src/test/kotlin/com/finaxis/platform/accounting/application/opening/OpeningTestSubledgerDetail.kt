package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.OpeningDetailTotal
import com.finaxis.platform.accounting.OpeningSubledgerDetail
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A test sub-ledger that reports, per batch, whatever totals a test sets for it (#520). It
 * stands in for a product's own detail, so a control line can be approved against a matching
 * position and refused against a changed one.
 */
class OpeningTestSubledgerDetail : OpeningSubledgerDetail {
    val totalsByBatch = ConcurrentHashMap<UUID, List<OpeningDetailTotal>>()

    override val kind: ControlSubledgerKind = ControlSubledgerKind.SAVINGS_DEPOSITS

    override fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningDetailTotal> = totalsByBatch[batchId].orEmpty()
}

/** Registers [OpeningTestSubledgerDetail] for the one test context that imports it. */
@TestConfiguration(proxyBeanMethods = false)
class OpeningTestSubledgerDetailConfiguration {
    @Bean
    fun openingTestSubledgerDetail(): OpeningTestSubledgerDetail = OpeningTestSubledgerDetail()
}
