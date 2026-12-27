package com.finaxis.platform.lifecycle.adapter.outbound.regulatory

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.BusinessCalendar
import com.finaxis.platform.payments.PaymentDeadline
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.application.resolution.PolicySnapshots
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import org.junit.jupiter.api.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The last days unexplained money gets from a tenant's pack (#577, ADR 0067 M8). */
class RegulatoryPaymentDeadlinesTests {
    private val organisationId = uuidV7()
    private val branchId = uuidV7()

    @Test
    fun `the days of the pack are counted in business days of the branch`() {
        val deadline = of(snapshot(resolve = "2", escalate = "7"))
        // Friday the 4th: Monday and Tuesday, then the Tuesday after.
        assertEquals(
            PaymentDeadline(LocalDate.of(2071, 9, 8), LocalDate.of(2071, 9, 15)),
            deadline,
        )
    }

    @Test
    fun `a pack that states neither gives no date`() {
        assertEquals(PaymentDeadline(null, null), of(snapshot(resolve = null, escalate = null)))
    }

    @Test
    fun `each date stands on its own`() {
        assertEquals(
            PaymentDeadline(LocalDate.of(2071, 9, 7), null),
            of(snapshot(resolve = "1", escalate = null)),
        )
    }

    @Test
    fun `a tenant without a pack, or a version, gets no date`() {
        listOf(RegulatoryPolicyErrors.bindingMissing, RegulatoryPolicyErrors.packVersionMissing)
            .forEach { refusal -> assertEquals(PaymentDeadline(null, null), of { throw refusal }) }
    }

    @Test
    fun `altered content is never read as no deadline`() {
        val refused =
            assertFailsWith<ConflictException> {
                of { throw RegulatoryPolicyErrors.contentMismatch }
            }
        assertEquals(RegulatoryPolicyErrors.CONTENT_MISMATCH, refused.code)
    }

    private fun of(snapshot: PolicySnapshot): PaymentDeadline = of { snapshot }

    private fun of(answer: () -> PolicySnapshot): PaymentDeadline =
        RegulatoryPaymentDeadlines(FakePolicy(answer), Weekdays)
            .of(organisationId, branchId, FRIDAY)

    private fun snapshot(
        resolve: String?,
        escalate: String?,
    ): PolicySnapshot =
        PolicySnapshots.of(
            version(),
            listOfNotNull(
                resolve?.let { days(RegulatoryParameterCatalog.RECONCILIATION_RESOLVE_DAYS, it) },
                escalate?.let { days(RegulatoryParameterCatalog.RECONCILIATION_ESCALATE_DAYS, it) },
            ),
        )

    private fun days(
        key: String,
        value: String,
    ) = ValidatedParameter(key, RegulatoryParameterValueType.INTEGER, value, "ADR 0067 M8")

    private fun version() =
        RegulatoryPackVersion(
            id = uuidV7(),
            packId = uuidV7(),
            versionNumber = 2,
            status = RegulatoryPackVersionStatus.APPROVED,
            statusReason = null,
            effectiveFrom = LocalDate.of(2071, 1, 1),
            effectiveTo = null,
            changeSummary = "Deadline test version.",
            parameterRevision = 1,
            contentDigest = "0".repeat(64),
            proposedBy = uuidV7(),
            submittedBy = uuidV7(),
            submittedAt = OffsetDateTime.parse("2070-06-01T00:00:00Z"),
            approvedBy = uuidV7(),
            approvedAt = OffsetDateTime.parse("2070-06-02T00:00:00Z"),
            rowVersion = 1,
        )

    private class FakePolicy(
        private val answer: () -> PolicySnapshot,
    ) : RegulatoryPolicy {
        override fun forTenant(
            organisationId: UUID,
            businessDate: LocalDate,
        ): PolicySnapshot = answer()

        override fun forPack(
            packCode: String,
            date: LocalDate,
        ): PolicySnapshot = error("not used")
    }

    /** Monday to Friday, with no holiday. */
    private object Weekdays : BusinessCalendar {
        override fun isBusinessDay(
            organisationId: UUID,
            branchId: UUID?,
            date: LocalDate,
        ) = date.dayOfWeek !in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)

        override fun nextBusinessDay(
            organisationId: UUID,
            branchId: UUID?,
            date: LocalDate,
        ): LocalDate =
            generateSequence(date.plusDays(1)) { it.plusDays(1) }
                .first { isBusinessDay(organisationId, branchId, it) }

        override fun previousBusinessDay(
            organisationId: UUID,
            branchId: UUID?,
            date: LocalDate,
        ): LocalDate = error("not used")
    }

    private companion object {
        val FRIDAY: LocalDate = LocalDate.of(2071, 9, 4)
    }
}
