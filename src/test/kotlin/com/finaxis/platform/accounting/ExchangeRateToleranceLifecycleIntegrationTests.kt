package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceDecisionCommand
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceService
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceSnapshot
import com.finaxis.platform.accounting.application.rates.ListExchangeRateTolerancesQuery
import com.finaxis.platform.accounting.application.rates.ProposeExchangeRateToleranceCommand
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE_TOLERANCE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tolerance on declared exchange rates, through the real service, guard, audit writer and
 * PostgreSQL (#444, ADR 0054 decisions 3, 4 and 8): administrators only, the second-person rule on
 * propose, approve and retire, the replacement of an approved band in one transaction (so the
 * posting check never lapses between two bands), and audit rows that never carry the band or a
 * reason. Not a balance-bearing write path: no journal is posted (ADR 0018).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ExchangeRateToleranceLifecycleIntegrationTests(
    private val tolerances: ExchangeRateToleranceService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `only administrators hold the tolerance codes, and the seeded accounting roles do not`() {
        val tenant = tenant("roles")

        listOf(tenant.operator, tenant.approver).forEach { actor ->
            assertFailsWith<MissingPermissionException> { tenant.propose(actor) }
        }
        val row = tenant.propose(tenant.admin)
        listOf(tenant.operator, tenant.approver).forEach { actor ->
            assertFailsWith<MissingPermissionException> {
                tenant.decide(actor, row) { command -> tolerances.approve(command) }
            }
        }
        assertEquals(ExchangeRateToleranceStatus.PENDING, tenant.status(row.id))
    }

    @Test
    fun `a second administrator approves, the first never does, and no band is audited`() {
        val tenant = tenant("approve")
        val row = tenant.propose(tenant.admin, bps = 275, age = 2)

        val self =
            assertFailsWith<ForbiddenOperationException> {
                tenant.decide(tenant.admin, row) { tolerances.approve(it) }
            }
        assertEquals(SELF_APPROVAL, self.code)
        assertEquals(1, tenant.denied("exchange_rate_tolerance.approve", SELF_APPROVAL))

        val approved = tenant.decide(tenant.secondAdmin, row) { tolerances.approve(it) }

        assertEquals(ExchangeRateToleranceStatus.APPROVED, approved.status)
        assertEquals(275, approved.toleranceBps)
        assertEquals(2, approved.maxRateAgeDays)
        assertEquals(1, tenant.auditCount("exchange_rate_tolerance.propose", "SUCCESS"))
        assertEquals(1, tenant.auditCount("exchange_rate_tolerance.approve", "SUCCESS"))
        // The band is a number a row's own uuids and timestamps can spell by chance, so it is
        // not fed to the substring scan: no audit fact may hold it, whole, instead.
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId)
        AccountingAuditScan.rows(dsl, tenant.organisationId).forEach { row ->
            assertTrue(
                row.metadata.values.none { it.toString() == "275" },
                "${row.action} stores the band as a fact",
            )
        }
    }

    @Test
    fun `the band and the age are bounded, and a second proposal of a scope is a conflict`() {
        val tenant = tenant("bounds")

        listOf(-1 to 0, 10_001 to 0, 0 to -1, 0 to 32).forEach { (bps, age) ->
            assertEquals(
                INVALID,
                assertFailsWith<ApplicationException> {
                    tenant.propose(tenant.admin, bps, age)
                }.code,
            )
        }
        assertEquals(0L, tenant.count())
        tenant.propose(tenant.admin, bps = 0, age = 31)
        assertEquals(
            PENDING,
            assertFailsWith<ApplicationException> { tenant.propose(tenant.secondAdmin) }.code,
        )
        assertEquals("USD", tenant.propose(tenant.admin, currency = "USD").currencyCode)
        assertEquals(
            "accounting.exchange_rate_currency_functional",
            assertFailsWith<ApplicationException> {
                tenant.propose(tenant.admin, currency = "KES")
            }.code,
        )
    }

    @Test
    fun `a rejection keeps its reason on the row, and only the proposer withdraws`() {
        val tenant = tenant("reject")
        val row = tenant.propose(tenant.admin)

        assertEquals(
            REASON_REQUIRED,
            assertFailsWith<ApplicationException> {
                tenant.decide(tenant.secondAdmin, row) { tolerances.reject(it) }
            }.code,
        )
        assertEquals(
            NOT_THE_PROPOSER,
            assertFailsWith<ForbiddenOperationException> {
                tenant.decide(tenant.secondAdmin, row) { tolerances.withdraw(it) }
            }.code,
        )
        val rejected =
            tenant.decide(tenant.secondAdmin, row, "Wider than policy allows") {
                tolerances.reject(it)
            }

        assertEquals("Wider than policy allows", rejected.decisionReason)
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "Wider than policy allows",
        )
        val again = tenant.propose(tenant.admin)
        assertEquals(
            ExchangeRateToleranceStatus.WITHDRAWN,
            tenant.decide(tenant.admin, again) { tolerances.withdraw(it) }.status,
        )
    }

    @Test
    fun `retiring needs someone other than the approver, and only an approved band retires`() {
        val tenant = tenant("retire")
        val approved = tenant.approved(tenant.admin, tenant.secondAdmin)

        assertEquals(
            RETIRER_IS_APPROVER,
            assertFailsWith<ForbiddenOperationException> {
                tenant.decide(tenant.secondAdmin, approved, "Unused") { tolerances.retire(it) }
            }.code,
        )
        assertEquals(1, tenant.denied("exchange_rate_tolerance.retire", RETIRER_IS_APPROVER))

        val retired = tenant.decide(tenant.admin, approved, "Unused") { tolerances.retire(it) }

        assertEquals(ExchangeRateToleranceStatus.RETIRED, retired.status)
        assertEquals(tenant.admin, retired.retiredBy)
        assertEquals(tenant.secondAdmin, retired.decidedBy, "the approval is kept")
        assertEquals(
            NOT_APPROVED,
            assertFailsWith<ApplicationException> {
                tenant.decide(tenant.admin, approved, "Unused") { tolerances.retire(it) }
            }.code,
        )
    }

    @Test
    fun `an approved successor replaces the band in one transaction, by a different approver`() {
        val tenant = tenant("replace")
        val first = tenant.approved(tenant.admin, tenant.secondAdmin)
        val successor = tenant.propose(tenant.admin, bps = 50)

        assertEquals(
            RETIRER_IS_APPROVER,
            assertFailsWith<ForbiddenOperationException> {
                tenant.decide(tenant.secondAdmin, successor) { tolerances.approve(it) }
            }.code,
        )
        assertEquals(ExchangeRateToleranceStatus.APPROVED, tenant.status(first.id))
        assertEquals(ExchangeRateToleranceStatus.PENDING, tenant.status(successor.id))

        val third = tenant.extraAdmin()
        tenant.decide(third, successor) { tolerances.approve(it) }

        assertEquals(ExchangeRateToleranceStatus.RETIRED, tenant.status(first.id))
        assertEquals(ExchangeRateToleranceStatus.APPROVED, tenant.status(successor.id))
        assertEquals(
            1L,
            tenant.countWhere(ExchangeRateToleranceStatus.APPROVED),
            "the scope never holds two approved bands, and never none between them",
        )
    }

    @Test
    fun `a currency override is its own scope beside the default`() {
        val tenant = tenant("override")
        val default = tenant.approved(tenant.admin, tenant.secondAdmin)
        val override = tenant.propose(tenant.admin, bps = 500, currency = "USD")

        tenant.decide(tenant.secondAdmin, override) { tolerances.approve(it) }

        assertEquals(ExchangeRateToleranceStatus.APPROVED, tenant.status(default.id))
        assertEquals(ExchangeRateToleranceStatus.APPROVED, tenant.status(override.id))
        assertEquals(2L, tenant.countWhere(ExchangeRateToleranceStatus.APPROVED))
    }

    @Test
    fun `reads need the view, are filtered and paged, and never cross a tenant`() {
        val tenant = tenant("reads")
        val stranger = tenant("reads-other")
        val row = tenant.approved(tenant.admin, tenant.secondAdmin)
        tenant.propose(tenant.admin, currency = "USD")
        stranger.propose(stranger.admin)
        val blind = tenant.memberHolding(AccountingPermissions.EXCHANGE_RATE_TOLERANCE_PROPOSE)

        assertEquals(2L, tenant.page(tenant.approver).totalItems)
        assertEquals(
            listOf(row.id),
            tenant.page(tenant.approver, ExchangeRateToleranceStatus.APPROVED).items.map { it.id },
        )
        assertEquals(1, tenant.page(tenant.approver, page = 1, pageSize = 1).items.size)
        assertEquals(
            row.id,
            withRequestContext {
                tolerances.get(tenant.organisationId, row.id, tenant.operator)
            }.id,
        )
        assertFailsWith<MissingPermissionException> {
            withRequestContext { tolerances.get(tenant.organisationId, row.id, blind) }
        }
        assertEquals(
            NOT_FOUND,
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    tolerances.get(stranger.organisationId, row.id, stranger.admin)
                }
            }.code,
        )
        assertNull(tenant.currencyOf(row.id))
    }

    private fun tenant(label: String) = Tenant(ExchangeRateTenantFixture(tenants, dsl, label))

    /** One tenant's moves, through the service in a request context. */
    private inner class Tenant(
        private val fixture: ExchangeRateTenantFixture,
    ) {
        val organisationId get() = fixture.organisationId
        val operator get() = fixture.operator
        val approver get() = fixture.approver
        val admin get() = fixture.admin
        val secondAdmin get() = fixture.secondAdmin

        fun extraAdmin(): UUID = fixture.extraAdmin()

        fun memberHolding(vararg codes: String) = fixture.memberHolding(*codes)

        fun auditCount(
            action: String,
            outcome: String,
        ) = fixture.auditCount(action, outcome)

        fun denied(
            action: String,
            refusalCode: String,
        ) = fixture.denied(action, refusalCode)

        fun propose(
            actor: UUID,
            bps: Int = 100,
            age: Int = 0,
            currency: String? = null,
        ): ExchangeRateToleranceSnapshot =
            withRequestContext {
                tolerances.propose(
                    ProposeExchangeRateToleranceCommand(organisationId, actor, currency, bps, age),
                )
            }

        fun decide(
            actor: UUID,
            row: ExchangeRateToleranceSnapshot,
            reason: String? = null,
            act: (ExchangeRateToleranceDecisionCommand) -> ExchangeRateToleranceSnapshot,
        ): ExchangeRateToleranceSnapshot =
            withRequestContext {
                act(ExchangeRateToleranceDecisionCommand(organisationId, row.id, actor, reason))
            }

        /** A default band proposed by [proposer] and approved by [approver]. */
        fun approved(
            proposer: UUID,
            approver: UUID,
        ): ExchangeRateToleranceSnapshot =
            decide(approver, propose(proposer)) { tolerances.approve(it) }

        fun page(
            actor: UUID,
            status: ExchangeRateToleranceStatus? = null,
            page: Int = 0,
            pageSize: Int? = null,
        ) = withRequestContext {
            tolerances.list(
                ListExchangeRateTolerancesQuery(organisationId, actor, status, page, pageSize),
            )
        }

        fun status(id: UUID) = ExchangeRateToleranceStatus.valueOf(row(id).status!!)

        fun currencyOf(id: UUID): String? = row(id).currencyCode

        fun count(): Long =
            dsl
                .fetchCount(
                    EXCHANGE_RATE_TOLERANCE,
                    EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID.eq(organisationId),
                ).toLong()

        fun countWhere(status: ExchangeRateToleranceStatus): Long =
            dsl
                .fetchCount(
                    EXCHANGE_RATE_TOLERANCE,
                    EXCHANGE_RATE_TOLERANCE.ORGANISATION_ID
                        .eq(organisationId)
                        .and(EXCHANGE_RATE_TOLERANCE.STATUS.eq(status.name)),
                ).toLong()

        private fun row(id: UUID) =
            dsl
                .selectFrom(EXCHANGE_RATE_TOLERANCE)
                .where(EXCHANGE_RATE_TOLERANCE.ID.eq(id))
                .fetchSingle()
    }

    private companion object {
        const val SELF_APPROVAL = "accounting.exchange_rate_tolerance_self_approval"
        const val NOT_THE_PROPOSER = "accounting.exchange_rate_tolerance_not_the_proposer"
        const val RETIRER_IS_APPROVER = "accounting.exchange_rate_tolerance_retirer_is_approver"
        const val NOT_APPROVED = "accounting.exchange_rate_tolerance_not_approved"
        const val NOT_FOUND = "accounting.exchange_rate_tolerance_not_found"
        const val PENDING = "accounting.exchange_rate_tolerance_pending"
        const val INVALID = "accounting.exchange_rate_tolerance_invalid"
        const val REASON_REQUIRED = "accounting.exchange_rate_tolerance_reason_required"
    }
}
