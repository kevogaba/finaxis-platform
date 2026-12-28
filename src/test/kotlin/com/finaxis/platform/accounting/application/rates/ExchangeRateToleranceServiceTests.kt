package com.finaxis.platform.accounting.application.rates

import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The rules of [ExchangeRateToleranceService] against in-memory ports (#444, ADR 0054 decisions 3
 * and 4): the bounds of a band, the two-person rule on propose, approve and retire, the replacement
 * of an approved band in the same transaction, and audit rows that never carry the band.
 */
class ExchangeRateToleranceServiceTests {
    private val store = InMemoryExchangeRateToleranceStore()
    private val permissions = FakeAccountingPermissionGuard()
    private val audits = RecordingAudits()
    private val auditService = AuditService(audits, Clock.systemUTC())
    private val service =
        ExchangeRateToleranceService(
            tolerances = store,
            tenants = tenantWithFunctionalCurrency("KES"),
            permissions = permissions,
            controls = AccountingControls(permissions, NoAmbientContext, auditService),
            auditService = auditService,
            pagination = PaginationProperties(),
            snapshots = SnapshotIsolationGuard { _: RequiredSnapshotIsolation, _: String -> },
        )

    @Test
    fun `a proposal is pending, scoped, and audits the scope and never the band`() {
        val row = service.propose(proposal(bps = 250, age = 3))

        assertEquals(ExchangeRateToleranceStatus.PENDING, row.status)
        assertNull(row.currencyCode)
        assertEquals(250, row.toleranceBps)
        assertEquals(3, row.maxRateAgeDays)
        assertEquals(
            listOf(AccountingPermissions.EXCHANGE_RATE_TOLERANCE_PROPOSE),
            permissions.checkedCodes,
        )
        val audit = audits.saved.single()
        assertEquals("exchange_rate_tolerance.propose", audit.action)
        assertEquals(mapOf("status" to "PENDING"), audit.metadata)

        val override = service.propose(proposal(currency = "USD", bps = 50))
        assertEquals("USD", override.currencyCode)
        assertEquals("USD", audits.saved.last().metadata["currencyCode"])
    }

    @Test
    fun `the band and the age are bounded and a currency override is a foreign settlement one`() {
        listOf(-1 to 0, 10_001 to 0, 0 to -1, 0 to 32).forEach { (bps, age) ->
            assertEquals(
                PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_INVALID,
                assertFailsWith<ApplicationException> {
                    service.propose(proposal(bps = bps, age = age))
                }.code,
                "$bps $age",
            )
        }
        assertEquals(0, service.propose(proposal(bps = 0, age = 31, currency = "USD")).toleranceBps)
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_CURRENCY_FUNCTIONAL,
            assertFailsWith<ApplicationException> {
                service.propose(proposal(currency = "KES"))
            }.code,
        )
        assertEquals(
            "accounting.currency_invalid",
            assertFailsWith<ApplicationException> {
                service.propose(proposal(currency = "XXX"))
            }.code,
        )
        assertEquals(10_000, service.propose(proposal(bps = 10_000, currency = "EUR")).toleranceBps)
    }

    @Test
    fun `a scope has one pending proposal`() {
        service.propose(proposal())

        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_PENDING,
            assertFailsWith<ConflictException> { service.propose(proposal(bps = 5)) }.code,
        )
        assertEquals("USD", service.propose(proposal(currency = "USD")).currencyCode)
    }

    @Test
    fun `the proposer never approves or rejects, and a second person decides`() {
        val row = service.propose(proposal())
        audits.saved.clear()

        listOf<() -> Unit>(
            { service.approve(decision(row, MAKER)) },
            { service.reject(decision(row, MAKER, "No")) },
        ).forEach {
            val failure = assertFailsWith<ForbiddenOperationException> { it() }
            assertEquals(PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_SELF_APPROVAL, failure.code)
        }
        assertEquals(2, audits.saved.count { it.outcome == AuditOutcome.DENIED })

        val approved = service.approve(decision(row, CHECKER))

        assertEquals(ExchangeRateToleranceStatus.APPROVED, approved.status)
        assertEquals(CHECKER, approved.decidedBy)
        assertEquals(MAKER.toString(), audits.saved.last().metadata["requestedBy"])
        assertTrue(
            permissions.checkedCodes.contains(
                AccountingPermissions.EXCHANGE_RATE_TOLERANCE_APPROVE,
            ),
        )
    }

    @Test
    fun `a rejection needs a bounded reason that stays on the row`() {
        val row = service.propose(proposal())
        audits.saved.clear()

        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_REASON_REQUIRED,
            assertFailsWith<ApplicationException> {
                service.reject(decision(row, CHECKER, null))
            }.code,
        )
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_REASON_TOO_LONG,
            assertFailsWith<ApplicationException> {
                service.reject(decision(row, CHECKER, "r".repeat(501)))
            }.code,
        )
        audits.saved.clear()

        val rejected = service.reject(decision(row, CHECKER, "Too wide"))

        assertEquals("Too wide", rejected.decisionReason)
        assertEquals(8, audits.saved.single().metadata["reasonLength"])
        assertTrue(
            audits.saved
                .single()
                .metadata.values
                .none { it.toString() == "Too wide" },
        )
    }

    @Test
    fun `only the proposer withdraws, and a decided proposal is not pending`() {
        val row = service.propose(proposal())

        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_NOT_THE_PROPOSER,
            assertFailsWith<ForbiddenOperationException> {
                service.withdraw(decision(row, CHECKER))
            }.code,
        )
        assertEquals(
            ExchangeRateToleranceStatus.WITHDRAWN,
            service.withdraw(decision(row, MAKER)).status,
        )
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_NOT_PENDING,
            assertFailsWith<ConflictException> { service.approve(decision(row, CHECKER)) }.code,
        )
    }

    @Test
    fun `an approved band is retired by someone other than its approver`() {
        val row = approved(CHECKER)

        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_RETIRER_IS_APPROVER,
            assertFailsWith<ForbiddenOperationException> {
                service.retire(decision(row, CHECKER, "Unused"))
            }.code,
        )
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_REASON_REQUIRED,
            assertFailsWith<ApplicationException> {
                service.retire(decision(row, MAKER, " "))
            }.code,
        )
        val retired = service.retire(decision(row, MAKER, "Unused"))

        assertEquals(ExchangeRateToleranceStatus.RETIRED, retired.status)
        assertEquals(MAKER, retired.retiredBy)
        assertEquals("Unused", retired.retirementReason)
        assertEquals(6, audits.saved.last().metadata["reasonLength"])
        assertEquals("exchange_rate_tolerance.retire", audits.saved.last().action)
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_NOT_APPROVED,
            assertFailsWith<ConflictException> {
                service.retire(decision(row, MAKER, "Unused"))
            }.code,
        )
    }

    @Test
    fun `approving a band for a scope replaces the approved one, by a different approver`() {
        val first = approved(CHECKER)
        val successor = service.propose(proposal(bps = 100))

        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_RETIRER_IS_APPROVER,
            assertFailsWith<ForbiddenOperationException> {
                service.approve(decision(successor, CHECKER))
            }.code,
        )
        assertEquals(ExchangeRateToleranceStatus.APPROVED, store.rows.getValue(first.id).status)
        assertEquals(ExchangeRateToleranceStatus.PENDING, store.rows.getValue(successor.id).status)

        val third = UUID.randomUUID()
        service.approve(decision(successor, third))

        assertEquals(ExchangeRateToleranceStatus.RETIRED, store.rows.getValue(first.id).status)
        assertEquals(third, store.rows.getValue(first.id).retiredBy)
        assertNull(store.rows.getValue(first.id).retirementReason)
        assertEquals(ExchangeRateToleranceStatus.APPROVED, store.rows.getValue(successor.id).status)
    }

    @Test
    fun `each act checks its own permission first`() {
        val row = service.propose(proposal())
        permissions.checks.clear()
        audits.saved.clear()

        listOf(
            AccountingPermissions.EXCHANGE_RATE_TOLERANCE_PROPOSE to
                { service.propose(proposal(currency = "USD")) },
            AccountingPermissions.EXCHANGE_RATE_TOLERANCE_PROPOSE to
                { service.withdraw(decision(row, MAKER)) },
            AccountingPermissions.EXCHANGE_RATE_TOLERANCE_APPROVE to
                { service.approve(decision(row, CHECKER)) },
            AccountingPermissions.EXCHANGE_RATE_TOLERANCE_APPROVE to
                { service.reject(decision(row, CHECKER, "No")) },
            AccountingPermissions.EXCHANGE_RATE_TOLERANCE_APPROVE to
                { service.retire(decision(row, CHECKER)) },
            AccountingPermissions.EXCHANGE_RATE_VIEW to
                { service.get(ORGANISATION, row.id, CHECKER) },
            AccountingPermissions.EXCHANGE_RATE_VIEW to
                { service.list(ListExchangeRateTolerancesQuery(ORGANISATION, CHECKER)) },
        ).forEach { (code, act) ->
            permissions.refuse(code)
            assertEquals(code, assertFailsWith<MissingPermissionException> { act() }.permissionCode)
            permissions.allow(code)
        }
        assertEquals(1, store.rows.size)
        assertTrue(audits.saved.isEmpty())
    }

    @Test
    fun `reads are tenant-scoped, filterable and bounded`() {
        val row = approved(CHECKER)
        service.propose(proposal(currency = "USD"))

        assertEquals(row, service.get(ORGANISATION, row.id, CHECKER))
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_NOT_FOUND,
            assertFailsWith<ApplicationException> {
                service.get(UUID.randomUUID(), row.id, CHECKER)
            }.code,
        )
        assertEquals(
            2L,
            service.list(ListExchangeRateTolerancesQuery(ORGANISATION, CHECKER)).totalItems,
        )
        assertEquals(
            1L,
            service
                .list(
                    ListExchangeRateTolerancesQuery(
                        ORGANISATION,
                        CHECKER,
                        status = ExchangeRateToleranceStatus.APPROVED,
                    ),
                ).totalItems,
        )
        assertEquals(
            PostingErrorCodes.HISTORY_PAGE_INVALID,
            assertFailsWith<ApplicationException> {
                service.list(ListExchangeRateTolerancesQuery(ORGANISATION, CHECKER, pageSize = 101))
            }.code,
        )
    }

    private fun approved(approver: UUID): ExchangeRateToleranceSnapshot =
        service.approve(decision(service.propose(proposal()), approver))

    private fun proposal(
        currency: String? = null,
        bps: Int = 100,
        age: Int = 0,
    ) = ProposeExchangeRateToleranceCommand(ORGANISATION, MAKER, currency, bps, age)

    private fun decision(
        row: ExchangeRateToleranceSnapshot,
        actor: UUID,
        reason: String? = null,
    ) = ExchangeRateToleranceDecisionCommand(ORGANISATION, row.id, actor, reason)

    private companion object {
        val ORGANISATION: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val CHECKER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
    }
}
