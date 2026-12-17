package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdDecisionCommand
import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdService
import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdSnapshot
import com.finaxis.platform.accounting.application.watch.ListBalanceWatchThresholdsQuery
import com.finaxis.platform.accounting.application.watch.ProposeBalanceWatchThresholdCommand
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.BalanceWatchThresholdStatus
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.jooq.tables.references.BALANCE_WATCH_THRESHOLD
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The balance-watch thresholds, through the real service, guard, audit writer and PostgreSQL
 * (#449): administrators only, the second-person rule on approve and reject, the replacement of an
 * approved threshold in one transaction (so the watch never lapses between two), and audit rows
 * that never carry the amount or a reason. Not a balance-bearing write path: no journal is posted
 * (ADR 0018).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BalanceWatchThresholdLifecycleIntegrationTests(
    private val thresholds: BalanceWatchThresholdService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `only administrators hold the threshold codes, and the seeded accounting roles do not`() {
        val tenant = tenant("roles")

        listOf(tenant.operator, tenant.approver).forEach { actor ->
            assertFailsWith<MissingPermissionException> { tenant.propose(actor) }
        }
        val row = tenant.propose(tenant.admin)
        listOf(tenant.operator, tenant.approver).forEach { actor ->
            assertFailsWith<MissingPermissionException> {
                tenant.decide(actor, row) { thresholds.approve(it) }
            }
        }
        assertEquals(BalanceWatchThresholdStatus.PENDING, tenant.status(row.id))
    }

    @Test
    fun `a second administrator approves, the first never does, and no amount is audited`() {
        val tenant = tenant("approve")
        val row = tenant.propose(tenant.admin, "4271.5")

        val self =
            assertFailsWith<ForbiddenOperationException> {
                tenant.decide(tenant.admin, row) { thresholds.approve(it) }
            }
        assertEquals(SELF_APPROVAL, self.code)
        assertEquals(1, tenant.denied("balance_watch_threshold.approve", SELF_APPROVAL))

        val approved = tenant.decide(tenant.secondAdmin, row) { thresholds.approve(it) }

        assertEquals(BalanceWatchThresholdStatus.APPROVED, approved.status)
        assertEquals(0, BigDecimal("4271.5").compareTo(approved.thresholdAmount))
        assertEquals(1, tenant.auditCount("balance_watch_threshold.propose", "SUCCESS"))
        assertEquals(1, tenant.auditCount("balance_watch_threshold.approve", "SUCCESS"))
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId)
        AccountingAuditScan.rows(dsl, tenant.organisationId).forEach { audit ->
            assertTrue(
                audit.metadata.values.none { it.toString().contains("4271") },
                "${audit.action} stores the amount as a fact",
            )
        }
    }

    @Test
    fun `the amount is bounded, and a second proposal of a kind is a conflict`() {
        val tenant = tenant("bounds")

        listOf("-1", "0.0000001", "100000000000000000").forEach { amount ->
            assertEquals(
                INVALID,
                assertFailsWith<ApplicationException> {
                    tenant.propose(tenant.admin, amount)
                }.code,
            )
        }
        assertEquals(0L, tenant.count())
        tenant.propose(tenant.admin, "0")
        assertEquals(
            PENDING,
            assertFailsWith<ApplicationException> { tenant.propose(tenant.secondAdmin) }.code,
        )
        tenant.propose(tenant.admin, "5", BalanceWatchKind.CLEARING)
    }

    @Test
    fun `a rejection keeps its reason on the row, and only the proposer withdraws`() {
        val tenant = tenant("reject")
        val row = tenant.propose(tenant.admin)

        assertEquals(
            REASON_REQUIRED,
            assertFailsWith<ApplicationException> {
                tenant.decide(tenant.secondAdmin, row) { thresholds.reject(it) }
            }.code,
        )
        assertEquals(
            NOT_THE_PROPOSER,
            assertFailsWith<ForbiddenOperationException> {
                tenant.decide(tenant.secondAdmin, row) { thresholds.withdraw(it) }
            }.code,
        )
        val rejected =
            tenant.decide(tenant.secondAdmin, row, "Too generous for a suspense account") {
                thresholds.reject(it)
            }

        assertEquals("Too generous for a suspense account", rejected.decisionReason)
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.organisationId,
            "Too generous for a suspense account",
        )
        val again = tenant.propose(tenant.admin)
        assertEquals(
            BalanceWatchThresholdStatus.WITHDRAWN,
            tenant.decide(tenant.admin, again) { thresholds.withdraw(it) }.status,
        )
    }

    @Test
    fun `an approved successor supersedes the threshold in one transaction`() {
        val tenant = tenant("replace")
        val first = tenant.approved(tenant.admin, tenant.secondAdmin)
        val successor = tenant.propose(tenant.admin, "50")

        tenant.decide(tenant.secondAdmin, successor) { thresholds.approve(it) }

        assertEquals(BalanceWatchThresholdStatus.SUPERSEDED, tenant.status(first.id))
        assertEquals(BalanceWatchThresholdStatus.APPROVED, tenant.status(successor.id))
        assertEquals(
            1L,
            tenant.countWhere(BalanceWatchThresholdStatus.APPROVED),
            "the kind never holds two approved thresholds, and never none between them",
        )
    }

    @Test
    fun `a kind is its own scope beside the other`() {
        val tenant = tenant("kinds")
        val suspense = tenant.approved(tenant.admin, tenant.secondAdmin)
        val clearing =
            tenant.decide(tenant.secondAdmin, tenant.propose(tenant.admin, "9", CLEARING)) {
                thresholds.approve(it)
            }

        assertEquals(BalanceWatchThresholdStatus.APPROVED, tenant.status(suspense.id))
        assertEquals(BalanceWatchThresholdStatus.APPROVED, tenant.status(clearing.id))
        assertEquals(2L, tenant.countWhere(BalanceWatchThresholdStatus.APPROVED))
    }

    @Test
    fun `reads need gl_account view, are filtered and paged, and never cross a tenant`() {
        val tenant = tenant("reads")
        val stranger = tenant("reads-other")
        val row = tenant.approved(tenant.admin, tenant.secondAdmin)
        tenant.propose(tenant.admin, "7", CLEARING)
        stranger.propose(stranger.admin)
        val blind = tenant.memberHolding(AccountingPermissions.BALANCE_WATCH_THRESHOLD_PROPOSE)

        assertEquals(2L, tenant.page(tenant.approver).totalItems)
        assertEquals(
            listOf(row.id),
            tenant.page(tenant.approver, BalanceWatchThresholdStatus.APPROVED).items.map { it.id },
        )
        assertEquals(1, tenant.page(tenant.approver, page = 1, pageSize = 1).items.size)
        assertEquals(
            row.id,
            withRequestContext {
                thresholds.get(tenant.organisationId, row.id, tenant.operator)
            }.id,
        )
        assertFailsWith<MissingPermissionException> {
            withRequestContext { thresholds.get(tenant.organisationId, row.id, blind) }
        }
        assertEquals(
            NOT_FOUND,
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    thresholds.get(stranger.organisationId, row.id, stranger.admin)
                }
            }.code,
        )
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
            amount: String = "1000",
            kind: BalanceWatchKind = BalanceWatchKind.SUSPENSE,
        ): BalanceWatchThresholdSnapshot =
            withRequestContext {
                thresholds.propose(
                    ProposeBalanceWatchThresholdCommand(
                        organisationId,
                        actor,
                        kind,
                        BigDecimal(amount),
                    ),
                )
            }

        fun decide(
            actor: UUID,
            row: BalanceWatchThresholdSnapshot,
            reason: String? = null,
            act: (BalanceWatchThresholdDecisionCommand) -> BalanceWatchThresholdSnapshot,
        ): BalanceWatchThresholdSnapshot =
            withRequestContext {
                act(BalanceWatchThresholdDecisionCommand(organisationId, row.id, actor, reason))
            }

        /** A suspense threshold proposed by [proposer] and approved by [approver]. */
        fun approved(
            proposer: UUID,
            approver: UUID,
        ): BalanceWatchThresholdSnapshot =
            decide(approver, propose(proposer)) { thresholds.approve(it) }

        fun page(
            actor: UUID,
            status: BalanceWatchThresholdStatus? = null,
            page: Int = 0,
            pageSize: Int? = null,
        ) = withRequestContext {
            thresholds.list(
                ListBalanceWatchThresholdsQuery(organisationId, actor, status, page, pageSize),
            )
        }

        fun status(id: UUID) =
            BalanceWatchThresholdStatus.valueOf(
                dsl
                    .selectFrom(BALANCE_WATCH_THRESHOLD)
                    .where(BALANCE_WATCH_THRESHOLD.ID.eq(id))
                    .fetchSingle()
                    .status!!,
            )

        fun count(): Long =
            dsl
                .fetchCount(
                    BALANCE_WATCH_THRESHOLD,
                    BALANCE_WATCH_THRESHOLD.ORGANISATION_ID.eq(organisationId),
                ).toLong()

        fun countWhere(status: BalanceWatchThresholdStatus): Long =
            dsl
                .fetchCount(
                    BALANCE_WATCH_THRESHOLD,
                    BALANCE_WATCH_THRESHOLD.ORGANISATION_ID
                        .eq(organisationId)
                        .and(BALANCE_WATCH_THRESHOLD.STATUS.eq(status.name)),
                ).toLong()
    }

    private companion object {
        val CLEARING = BalanceWatchKind.CLEARING
        const val SELF_APPROVAL = "accounting.balance_watch_threshold_self_approval"
        const val NOT_THE_PROPOSER = "accounting.balance_watch_threshold_not_the_proposer"
        const val NOT_FOUND = "accounting.balance_watch_threshold_not_found"
        const val PENDING = "accounting.balance_watch_threshold_pending"
        const val INVALID = "accounting.balance_watch_threshold_invalid"
        const val REASON_REQUIRED = "accounting.balance_watch_threshold_reason_required"
    }
}
