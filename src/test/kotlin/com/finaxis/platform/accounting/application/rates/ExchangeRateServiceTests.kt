package com.finaxis.platform.accounting.application.rates

import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateType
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The rules of [ExchangeRateService] against in-memory ports (#444, ADR 0054 decisions 1, 2, 8):
 * what a proposal must be, who may decide, what a correction does to the rate it replaces, and
 * what the audit rows may carry. The SQL and the locking are
 * [com.finaxis.platform.accounting.ExchangeRateLifecycleIntegrationTests]'.
 */
class ExchangeRateServiceTests {
    private val store = InMemoryExchangeRateStore()
    private val permissions = FakeAccountingPermissionGuard()
    private val audits = RecordingAudits()
    private val auditService = AuditService(audits, Clock.systemUTC())
    private val service =
        ExchangeRateService(
            rates = store,
            tenants = tenantWithFunctionalCurrency("KES"),
            permissions = permissions,
            controls = AccountingControls(permissions, NoAmbientContext, auditService),
            auditService = auditService,
            pagination = PaginationProperties(),
            snapshots = SnapshotIsolationGuard { _: RequiredSnapshotIsolation, _: String -> },
        )

    @Test
    fun `a proposal is pending, names its key and audits no value`() {
        val rate = service.propose(proposal(rate("129.5"))).single()

        assertEquals(ExchangeRateStatus.PENDING, rate.status)
        assertEquals("USD", rate.currencyCode)
        assertEquals("KES", rate.functionalCurrencyCode)
        assertEquals(0, BigDecimal("129.5").compareTo(rate.functionalPerUnitRate))
        assertEquals(listOf(AccountingPermissions.EXCHANGE_RATE_PROPOSE), permissions.checkedCodes)
        val row = audits.saved.single()
        assertEquals("exchange_rate.propose", row.action)
        assertEquals(rate.id.toString(), row.resourceId)
        assertEquals(
            mapOf(
                "currencyCode" to "USD",
                "rateType" to "DAILY",
                "rateDate" to DATE.toString(),
                "status" to "PENDING",
            ),
            row.metadata,
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1", "0.00000000001", "12345678901"])
    fun `a rate that is not positive or does not fit is refused, never rounded`(rate: String) {
        val failure =
            assertFailsWith<ApplicationException> { service.propose(proposal(rate(rate))) }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_INVALID, failure.code)
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun `the currency must be a settlement currency other than the functional one`() {
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_CURRENCY_FUNCTIONAL,
            assertFailsWith<ApplicationException> {
                service.propose(proposal(rate("1", currency = "KES")))
            }.code,
        )
        listOf("XXX", "XAU", "usd", "ZZZ").forEach {
            assertEquals(
                "accounting.currency_invalid",
                assertFailsWith<ApplicationException> {
                    service.propose(proposal(rate("1", currency = it)))
                }.code,
                it,
            )
        }
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun `a batch holds one to a hundred rates, each for its own key, and is all or none`() {
        assertBatchRefused(emptyList())
        assertBatchRefused((1..101).map { rate("1.5", date = DATE.plusDays(it.toLong())) })
        assertBatchRefused(listOf(rate("1.5"), rate("1.6")))
        assertTrue(store.rows.isEmpty(), "a refused batch writes nothing")

        val hundred = (1..100).map { rate("1.5", date = DATE.plusDays(it.toLong())) }
        assertEquals(100, service.propose(proposal(*hundred.toTypedArray())).size)
        assertEquals(100, audits.saved.size)
    }

    @Test
    fun `a second pending proposal for a key is a conflict`() {
        service.propose(proposal(rate("1.5")))

        val failure = assertFailsWith<ConflictException> { service.propose(proposal(rate("1.6"))) }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_PENDING, failure.code)
    }

    @Test
    fun `the proposer never approves, and the refusal is audited`() {
        val rate = service.propose(proposal(rate("1.5"))).single()
        audits.saved.clear()

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                service.approve(decision(rate, MAKER))
            }

        assertEquals(PostingErrorCodes.EXCHANGE_RATE_SELF_APPROVAL, failure.code)
        assertEquals(ExchangeRateStatus.PENDING, store.rows.getValue(rate.id).status)
        val denied = audits.saved.single()
        assertEquals(AuditOutcome.DENIED, denied.outcome)
        assertEquals("exchange_rate.approve", denied.action)
        assertEquals(mapOf("refusalCode" to failure.code), denied.metadata)
    }

    @Test
    fun `a second person approves, and a correction supersedes the rate it replaces`() {
        val first = service.propose(proposal(rate("1.5"))).single()
        service.approve(decision(first, CHECKER))
        val correction = service.propose(proposal(rate("1.6"))).single()
        audits.saved.clear()

        val approved = service.approve(decision(correction, CHECKER))

        assertEquals(ExchangeRateStatus.APPROVED, approved.status)
        assertEquals(CHECKER, approved.decidedBy)
        assertEquals(ExchangeRateStatus.SUPERSEDED, store.rows.getValue(first.id).status)
        assertEquals(
            listOf(ExchangeRateStatus.SUPERSEDED, ExchangeRateStatus.APPROVED),
            store.rows.values.map { it.status },
        )
        val row = audits.saved.single()
        assertEquals("exchange_rate.approve", row.action)
        assertEquals(MAKER.toString(), row.metadata["requestedBy"])
        assertTrue(permissions.checkedCodes.contains(AccountingPermissions.EXCHANGE_RATE_APPROVE))
    }

    @Test
    fun `a rejection needs a bounded reason kept on the rate and out of the audit row`() {
        val rate = service.propose(proposal(rate("1.5"))).single()
        audits.saved.clear()

        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_REASON_REQUIRED,
            assertFailsWith<ApplicationException> {
                service.reject(decision(rate, CHECKER, " "))
            }.code,
        )
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_REASON_TOO_LONG,
            assertFailsWith<ApplicationException> {
                service.reject(decision(rate, CHECKER, "r".repeat(501)))
            }.code,
        )
        assertEquals(2, audits.saved.count { it.outcome == AuditOutcome.DENIED })
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_SELF_APPROVAL,
            assertFailsWith<ApplicationException> {
                service.reject(decision(rate, MAKER, "No"))
            }.code,
        )
        audits.saved.clear()

        val rejected = service.reject(decision(rate, CHECKER, "Wrong source"))

        assertEquals(ExchangeRateStatus.REJECTED, rejected.status)
        assertEquals("Wrong source", rejected.decisionReason)
        val row = audits.saved.single()
        assertEquals("exchange_rate.reject", row.action)
        assertEquals(12, row.metadata["reasonLength"])
        assertTrue(row.metadata.values.none { it.toString().contains("Wrong source") })
    }

    @Test
    fun `a batch decision names one to a hundred rates, each once, and audits every one`() {
        val rates =
            service.propose(proposal(rate("1.5"), rate("1.6", date = DATE.plusDays(1))))
        val ids = rates.map { it.id }
        audits.saved.clear()

        listOf(emptyList(), List(101) { UUID.randomUUID() }, listOf(ids[0], ids[0])).forEach {
            assertEquals(
                PostingErrorCodes.EXCHANGE_RATE_BATCH_INVALID,
                assertFailsWith<ApplicationException> { service.approveAll(decisions(it)) }.code,
            )
        }
        val rejected = service.rejectAll(decisions(ids.reversed(), "Wrong source"))

        assertEquals(ids.reversed(), rejected.map { it.id })
        assertEquals(setOf("Wrong source"), rejected.map { it.decisionReason }.toSet())
        assertEquals(ids.map { it.toString() }.toSet(), audits.saved.map { it.resourceId }.toSet())
        assertTrue(audits.saved.all { it.metadata["reasonLength"] == 12 })
    }

    @Test
    fun `an approved rate is revoked by someone other than its approver, for a reason`() {
        val rate = service.propose(proposal(rate("1.5"))).single()
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_NOT_APPROVED,
            assertFailsWith<ConflictException> {
                service.revoke(decision(rate, CHECKER, "Wrong"))
            }.code,
        )
        service.approve(decision(rate, CHECKER))
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_REVOKER_IS_APPROVER,
            assertFailsWith<ForbiddenOperationException> {
                service.revoke(decision(rate, CHECKER, "Wrong"))
            }.code,
        )
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_REASON_REQUIRED,
            assertFailsWith<ApplicationException> { service.revoke(decision(rate, MAKER)) }.code,
        )
        audits.saved.clear()

        val revoked = service.revoke(decision(rate, MAKER, "Wrong"))

        assertEquals(ExchangeRateStatus.REVOKED, revoked.status)
        assertEquals("exchange_rate.revoke", audits.saved.single().action)
        assertTrue(
            audits.saved
                .single()
                .metadata.values
                .none { it.toString() == "Wrong" },
        )
    }

    @Test
    fun `only the proposer withdraws`() {
        val rate = service.propose(proposal(rate("1.5"))).single()

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                service.withdraw(decision(rate, CHECKER))
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_NOT_THE_PROPOSER, failure.code)

        val withdrawn = service.withdraw(decision(rate, MAKER))
        assertEquals(ExchangeRateStatus.WITHDRAWN, withdrawn.status)
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_NOT_PENDING,
            assertFailsWith<ConflictException> { service.approve(decision(rate, CHECKER)) }.code,
        )
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_NOT_FOUND,
            assertFailsWith<ApplicationException> {
                service.approve(decision(rate, CHECKER).copy(rateId = UUID.randomUUID()))
            }.code,
        )
    }

    @Test
    fun `each act checks its own permission first`() {
        val rate = service.propose(proposal(rate("1.5"))).single()
        permissions.checks.clear()
        audits.saved.clear()

        listOf(
            AccountingPermissions.EXCHANGE_RATE_PROPOSE to
                { service.propose(proposal(rate("2", date = DATE.plusDays(1)))) },
            AccountingPermissions.EXCHANGE_RATE_PROPOSE to
                { service.withdraw(decision(rate, MAKER)) },
            AccountingPermissions.EXCHANGE_RATE_APPROVE to
                { service.approve(decision(rate, CHECKER)) },
            AccountingPermissions.EXCHANGE_RATE_APPROVE to
                { service.reject(decision(rate, CHECKER, "No")) },
            AccountingPermissions.EXCHANGE_RATE_APPROVE to
                { service.revoke(decision(rate, CHECKER, "No")) },
            AccountingPermissions.EXCHANGE_RATE_APPROVE to
                { service.approveAll(decisions(listOf(rate.id))) },
            AccountingPermissions.EXCHANGE_RATE_APPROVE to
                { service.rejectAll(decisions(listOf(rate.id), "No")) },
            AccountingPermissions.EXCHANGE_RATE_VIEW to
                { service.get(ORGANISATION, rate.id, CHECKER) },
            AccountingPermissions.EXCHANGE_RATE_VIEW to
                { service.list(ListExchangeRatesQuery(ORGANISATION, CHECKER)) },
        ).forEach { (code, act) ->
            permissions.refuse(code)
            val failure = assertFailsWith<MissingPermissionException> { act() }
            assertEquals(code, failure.permissionCode)
            permissions.allow(code)
        }
        assertEquals(PENDING_ONLY, store.rows.values.map { it.status })
        assertTrue(audits.saved.isEmpty(), "a refused permission writes no row")
    }

    @Test
    fun `reads are tenant-scoped and a page is bounded`() {
        val rate = service.propose(proposal(rate("1.5"))).single()

        assertEquals(rate, service.get(ORGANISATION, rate.id, CHECKER))
        assertEquals(
            PostingErrorCodes.EXCHANGE_RATE_NOT_FOUND,
            assertFailsWith<ApplicationException> {
                service.get(UUID.randomUUID(), rate.id, CHECKER)
            }.code,
        )
        assertEquals(1L, service.list(ListExchangeRatesQuery(ORGANISATION, CHECKER)).totalItems)
        listOf(-1 to 10, 0 to 0, 0 to 101).forEach { (page, size) ->
            assertEquals(
                PostingErrorCodes.HISTORY_PAGE_INVALID,
                assertFailsWith<ApplicationException> {
                    service.list(
                        ListExchangeRatesQuery(ORGANISATION, CHECKER, page = page, pageSize = size),
                    )
                }.code,
            )
        }
    }

    @Test
    fun `a date range that ends before it starts is refused after the permission check`() {
        service.propose(proposal(rate("1.5")))
        val filter = ExchangeRateFilter(rateDateFrom = DATE, rateDateTo = DATE.minusDays(1))

        assertEquals(
            PostingErrorCodes.REPORT_RANGE_INVALID,
            assertFailsWith<ApplicationException> {
                service.list(ListExchangeRatesQuery(ORGANISATION, CHECKER, filter))
            }.code,
        )
        assertEquals(
            1L,
            service
                .list(
                    ListExchangeRatesQuery(
                        ORGANISATION,
                        CHECKER,
                        ExchangeRateFilter(rateDateFrom = DATE, rateDateTo = DATE),
                    ),
                ).totalItems,
        )
    }

    private fun assertBatchRefused(rates: List<ProposedExchangeRate>) {
        val failure =
            assertFailsWith<ApplicationException> {
                service.propose(proposal(*rates.toTypedArray()))
            }
        assertEquals(PostingErrorCodes.EXCHANGE_RATE_BATCH_INVALID, failure.code)
    }

    private fun rate(
        value: String,
        currency: String = "USD",
        date: LocalDate = DATE,
    ) = ProposedExchangeRate(currency, ExchangeRateType.DAILY, date, BigDecimal(value))

    private fun proposal(vararg rates: ProposedExchangeRate) =
        ProposeExchangeRatesCommand(ORGANISATION, MAKER, rates.toList())

    private fun decision(
        rate: ExchangeRateSnapshot,
        actor: UUID,
        reason: String? = null,
    ) = ExchangeRateDecisionCommand(ORGANISATION, rate.id, actor, reason)

    private fun decisions(
        rateIds: List<UUID>,
        reason: String? = null,
    ) = DecideExchangeRatesCommand(ORGANISATION, CHECKER, rateIds, reason)

    private companion object {
        val ORGANISATION: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val CHECKER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
        val DATE: LocalDate = LocalDate.of(2026, 8, 31)
        val PENDING_ONLY = listOf(ExchangeRateStatus.PENDING)
    }
}
