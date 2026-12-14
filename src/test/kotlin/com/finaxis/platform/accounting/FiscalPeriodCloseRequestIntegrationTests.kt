package com.finaxis.platform.accounting

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.adapter.outbound.persistence.FiscalCalendarFixture
import com.finaxis.platform.accounting.application.FiscalPeriodCloseDecisionCommand
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestService
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestSnapshot
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestStatus
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.ListFiscalPeriodCloseRequestsQuery
import com.finaxis.platform.accounting.application.RequestFiscalPeriodCloseCommand
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_CLOSE_REQUEST
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.CreateOrUpdateTenantSettingCommand
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.TenantSettingsService
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A fiscal-period close as a request and an approval (#379, ADR 0048).
 *
 * The tenant switch `require_maker_checker_for_period_close` decides whether the direct close
 * exists; a request always needs a second person to approve or reject it, only its requester
 * withdraws it, and a pending request blocks the direct close whatever the switch says. The
 * approval is the close itself, so it carries the close's readiness, log row and audit row.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class FiscalPeriodCloseRequestIntegrationTests(
    private val lifecycle: FiscalPeriodLifecycleService,
    private val requests: FiscalPeriodCloseRequestService,
    private val periods: FiscalPeriodStateStore,
    private val settings: TenantSettingsService,
    private val transactionManager: PlatformTransactionManager,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val calendar = FiscalCalendarFixture(dsl)
    private val transactions = TransactionTemplate(transactionManager)
    private val probe = LockOverlapProbe(dsl)

    @Test
    fun `with the switch off, a pending request blocks the direct close until it is withdrawn`() {
        val tenant = tenant("off")
        val request = tenant.request(MAKER)

        assertEquals(REQUEST_PENDING, tenant.refusalOf { tenant.closeDirectly(MAKER) })
        assertEquals(FiscalPeriodStatus.OPEN, tenant.status())

        val withdrawn = withRequestContext { requests.withdraw(tenant.decision(request, MAKER)) }
        assertEquals(FiscalPeriodCloseRequestStatus.WITHDRAWN, withdrawn.status)
        assertEquals(MAKER, withdrawn.decidedBy)

        tenant.closeDirectly(MAKER)
        assertEquals(FiscalPeriodStatus.CLOSED, tenant.status())
    }

    @Test
    fun `with the switch on, only a second person's approval closes the period`() {
        val tenant = tenant("on")
        tenant.switchSecondActor(on = true)

        assertEquals(REQUIRES_APPROVAL, tenant.refusalOf { tenant.closeDirectly(MAKER) })
        val request = tenant.request(MAKER, reason = "August close")

        val self =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    lifecycle.approveCloseRequest(tenant.decision(request, MAKER))
                }
            }
        assertEquals(SELF_APPROVAL, self.code)
        assertEquals(1, tenant.denied("fiscal_period.close", SELF_APPROVAL))
        assertEquals(FiscalPeriodStatus.OPEN, tenant.status())

        val closed =
            withRequestContext {
                lifecycle.approveCloseRequest(tenant.decision(request, tenant.checker))
            }

        assertEquals(FiscalPeriodStatus.CLOSED, closed.status)
        assertEquals(FiscalPeriodStatus.CLOSED, tenant.status())
        val decided = tenant.requestRow(request.id)
        assertEquals(FiscalPeriodCloseRequestStatus.APPROVED.name, decided.status)
        assertEquals(tenant.checker, decided.decidedBy)
        assertEquals("August close", tenant.statusReason(), "the request's reason is the close's")
        val log = tenant.closeLogMetadata()
        assertEquals(request.id.toString(), log.get("closeRequestId").asText())
        assertEquals(MAKER.toString(), log.get("requestedBy").asText())
        assertTrue(log.has("closeProof"), "the approval records the close's proof: $log")
        val audit = tenant.auditMetadata("fiscal_period.close")
        assertEquals(request.id.toString(), audit.get("closeRequestId").asText())
        assertEquals(MAKER.toString(), audit.get("requestedBy").asText())
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.key.organisationId, "August close")
    }

    @Test
    fun `the requester cannot reject, and a rejection needs a reason it keeps on the request`() {
        val tenant = tenant("reject")
        val request = tenant.request(MAKER)

        val self =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { requests.reject(tenant.decision(request, MAKER, "No")) }
            }
        assertEquals(SELF_APPROVAL, self.code)
        assertEquals(1, tenant.denied("fiscal_period.close_request_reject", SELF_APPROVAL))
        assertEquals(
            REASON_REQUIRED,
            tenant.refusalOf {
                requests.reject(tenant.decision(request, tenant.checker, " "))
            },
        )
        assertEquals(1, tenant.denied("fiscal_period.close_request_reject", REASON_REQUIRED))

        val rejected =
            withRequestContext {
                requests.reject(tenant.decision(request, tenant.checker, "Accruals missing"))
            }

        assertEquals(FiscalPeriodCloseRequestStatus.REJECTED, rejected.status)
        assertEquals("Accruals missing", rejected.decisionReason)
        assertEquals(FiscalPeriodStatus.OPEN, tenant.status())
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            tenant.key.organisationId,
            "Accruals missing",
        )
    }

    @Test
    fun `only the requester withdraws a request`() {
        val tenant = tenant("withdraw")
        val request = tenant.request(MAKER)

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { requests.withdraw(tenant.decision(request, tenant.checker)) }
            }

        assertEquals(NOT_THE_REQUESTER, failure.code)
        assertEquals(1, tenant.denied("fiscal_period.close_request_withdraw", NOT_THE_REQUESTER))
        assertEquals(
            FiscalPeriodCloseRequestStatus.PENDING.name,
            tenant.requestRow(request.id).status,
        )
    }

    @Test
    fun `a request needs an open period with none pending, a person and a bounded reason`() {
        val tenant = tenant("request-rules")
        tenant.request(MAKER)
        assertEquals(REQUEST_PENDING, tenant.refusalOf { tenant.request(tenant.checker) })

        val future = tenant("request-future", FiscalPeriodStatus.FUTURE)
        assertEquals(TRANSITION_NOT_ALLOWED, future.refusalOf { future.request(MAKER) })

        val blank = tenant("request-reason")
        assertEquals(REASON_REQUIRED, blank.refusalOf { blank.request(MAKER, reason = "  ") })
        assertEquals(1, blank.denied("fiscal_period.close_request", REASON_REQUIRED))
        assertEquals(
            REASON_TOO_LONG,
            blank.refusalOf { blank.request(MAKER, reason = "x".repeat(MAX_REASON + 1)) },
        )
        assertEquals(1, blank.denied("fiscal_period.close_request", REASON_TOO_LONG))
        assertEquals(0, blank.requestCount())
    }

    @Test
    fun `a decided request is not decided again, and an unknown one is not found`() {
        val tenant = tenant("decided")
        val request = tenant.request(MAKER)
        withRequestContext { requests.withdraw(tenant.decision(request, MAKER)) }

        assertEquals(
            NOT_PENDING,
            tenant.refusalOf {
                lifecycle.approveCloseRequest(tenant.decision(request, tenant.checker))
            },
        )
        assertEquals(
            NOT_PENDING,
            tenant.refusalOf {
                requests.reject(tenant.decision(request, tenant.checker, "Late"))
            },
        )
        val stranger = tenant("decided-stranger")
        val elsewhere =
            FiscalPeriodCloseDecisionCommand(
                stranger.key.organisationId,
                request.id,
                stranger.checker,
            )
        assertEquals(
            NOT_FOUND,
            stranger.refusalOf { lifecycle.approveCloseRequest(elsewhere) },
            "another tenant's request reads as unknown",
        )
        assertEquals(NOT_FOUND, stranger.refusalOf { requests.withdraw(elsewhere) })
    }

    @Test
    fun `an approval the books refuse leaves the request pending and no trace of a close`() {
        // The approval's durable effects as atomicity probes (ADR 0018): the period's status, its
        // CLOSE log row, its close audit row and the request's decision. A refusal by the
        // readiness policy moves none of them; the approval moves all four.
        val tenant = tenant("atomic")
        val request = tenant.request(MAKER)
        val journal = tenant.pendingManualJournal()
        val fixture = FinancialTransactionAtomicityFixture(dsl, transactionManager, tenant.probes())

        val refused =
            assertFailsWith<ApplicationException> {
                fixture.assertLeavesNoTrace(emptyMap()) {
                    withRequestContext {
                        lifecycle.approveCloseRequest(tenant.decision(request, tenant.checker))
                    }
                }
            }
        assertEquals("accounting.fiscal_period_pending_manual_journals", refused.code)
        assertEquals(
            FiscalPeriodCloseRequestStatus.PENDING.name,
            tenant.requestRow(request.id).status,
        )

        dsl.deleteFrom(MANUAL_JOURNAL).where(MANUAL_JOURNAL.ID.eq(journal)).execute()
        fixture.assertLeavesNoTrace(
            mapOf("closed" to 1L, "log[CLOSE]" to 1L, "audit[close]" to 1L, "approved" to 1L),
        ) {
            withRequestContext {
                lifecycle.approveCloseRequest(tenant.decision(request, tenant.checker))
            }
        }
    }

    @Test
    fun `the history is a gated page, newest first, with each request's reasons`() {
        val tenant = tenant("history")
        val first = tenant.request(MAKER, reason = "First try")
        withRequestContext {
            requests.reject(tenant.decision(first, tenant.checker, "Too early"))
        }
        val second = tenant.request(MAKER, reason = "Second try")

        val page =
            withRequestContext {
                requests.list(ListFiscalPeriodCloseRequestsQuery(tenant.key, tenant.checker))
            }

        assertEquals(2, page.totalItems)
        assertEquals(listOf(second.id, first.id), page.items.map { it.id })
        assertEquals("Too early", page.items.last().decisionReason)
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext {
                requests.list(ListFiscalPeriodCloseRequestsQuery(tenant.key, newUser("history")))
            }
        }
    }

    @Test
    fun `a withdrawal and an approval race, and the one that waited finds nothing pending`() {
        // Decision 7: every act takes the period's lock, then the request's. A withdrawal holding
        // both makes the approval wait at the period, and the approval then reads the request as
        // the withdrawal left it.
        val tenant = tenant("race")
        val request = tenant.request(MAKER)
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val withdrawal =
                executor.submit {
                    transactions.execute {
                        withRequestContext { requests.withdraw(tenant.decision(request, MAKER)) }
                        holderPid.set(probe.currentBackendPid())
                        held.countDown()
                        assertTrue(release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    }
                }
            assertTrue(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            val approval =
                executor.submit<String> {
                    runCatching {
                        withRequestContext {
                            lifecycle.approveCloseRequest(tenant.decision(request, tenant.checker))
                        }
                    }.fold({ "closed" }, { (it as? ApplicationException)?.code ?: it.toString() })
                }
            probe.awaitBlockedBehind(holderPid.get())
            assertTrue(!approval.isDone, "the approval decided before the withdrawal committed")
            release.countDown()
            withdrawal.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

            assertEquals(NOT_PENDING, approval.get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        }
        assertEquals(FiscalPeriodStatus.OPEN, tenant.status())
        assertEquals(
            FiscalPeriodCloseRequestStatus.WITHDRAWN.name,
            tenant.requestRow(request.id).status,
        )
    }

    @Test
    fun `turning the switch on waits for a direct close that read it off`() {
        // Decision 2: the close reads the switch under the organisation row's shared lock, which
        // the setting's writer conflicts with, so the change cannot commit under a close that
        // acted on the old value.
        val tenant = tenant("switch")
        val closed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val close =
                executor.submit {
                    transactions.execute {
                        tenant.closeDirectly(MAKER)
                        holderPid.set(probe.currentBackendPid())
                        closed.countDown()
                        assertTrue(release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    }
                }
            assertTrue(closed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            val change = executor.submit { tenant.switchSecondActor(on = true) }
            probe.awaitBlockedBehind(holderPid.get())
            assertTrue(!change.isDone, "the switch changed under a close that read it")
            release.countDown()
            close.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            change.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
        assertEquals(FiscalPeriodStatus.CLOSED, tenant.status())
    }

    @Test
    fun `reading one request needs fiscal_period view and never crosses tenants`() {
        val tenant = tenant("get")
        val other = tenant("getother")
        val request = tenant.request(MAKER)
        val blind = newUser("blind")
        tenants.grantTenantPermissionsExactly(
            tenant.key.organisationId,
            blind,
            "fiscal_period.close",
        )

        assertEquals(
            request.id,
            withRequestContext { requests.get(tenant.key.organisationId, request.id, MAKER) }.id,
        )
        assertFailsWith<MissingPermissionException> {
            withRequestContext { requests.get(tenant.key.organisationId, request.id, blind) }
        }
        val foreign =
            assertFailsWith<ResourceNotFoundException> {
                withRequestContext { requests.get(other.key.organisationId, request.id, MAKER) }
            }
        assertEquals(NOT_FOUND, foreign.code)
    }

    private fun tenant(
        label: String,
        status: FiscalPeriodStatus = FiscalPeriodStatus.OPEN,
    ): Tenant {
        val organisationId = tenants.createActiveOrganisation("close-request-$label", MAKER)
        val checker = newUser(label)
        tenants.grantTenantAdmin(organisationId, checker)
        return Tenant(calendar.createPeriod(organisationId, status), checker)
    }

    /** A user per scenario, so nothing accumulates roles another suite counts. */
    private fun newUser(label: String): UUID {
        val username = "period.close.request.$label.${UUID.randomUUID()}"
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.USERNAME, username)
            .set(USER_ACCOUNT.EMAIL, "$username@finaxis.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Fiscal Period Close Request")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .returning(USER_ACCOUNT.ID)
            .fetchOne()!!
            .id!!
    }

    /** One tenant's one period, its second person, and the moves a scenario makes. */
    private inner class Tenant(
        val key: FiscalPeriodKey,
        val checker: UUID,
    ) {
        fun request(
            actorId: UUID,
            reason: String = "Month end",
        ): FiscalPeriodCloseRequestSnapshot =
            withRequestContext {
                requests.request(RequestFiscalPeriodCloseCommand(key, actorId, reason))
            }

        fun decision(
            request: FiscalPeriodCloseRequestSnapshot,
            actorId: UUID,
            reason: String? = null,
        ) = FiscalPeriodCloseDecisionCommand(key.organisationId, request.id, actorId, reason)

        fun closeDirectly(actorId: UUID) {
            withRequestContext {
                lifecycle.close(FiscalPeriodStateChangeCommand(key, actorId, "Month end"))
            }
        }

        fun switchSecondActor(on: Boolean) {
            withRequestContext {
                settings.createOrUpdate(
                    CreateOrUpdateTenantSettingCommand(
                        organisationId = key.organisationId,
                        key = TenantSettingCatalog.MAKER_CHECKER_PERIOD_CLOSE_KEY,
                        value = on.toString(),
                        actorId = MAKER,
                    ),
                )
            }
        }

        fun refusalOf(block: () -> Unit): String =
            assertFailsWith<ApplicationException> { withRequestContext(block) }.code

        fun status() = requireNotNull(periods.findById(key)).status

        fun statusReason() =
            dsl
                .select(ACCOUNTING_FISCAL_PERIOD.STATUS_REASON)
                .from(ACCOUNTING_FISCAL_PERIOD)
                .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(key.fiscalPeriodId))
                .fetchOne(ACCOUNTING_FISCAL_PERIOD.STATUS_REASON)

        fun requestRow(id: UUID) =
            dsl
                .selectFrom(FISCAL_PERIOD_CLOSE_REQUEST)
                .where(FISCAL_PERIOD_CLOSE_REQUEST.ID.eq(id))
                .fetchSingle()

        fun requestCount() =
            dsl.fetchCount(
                FISCAL_PERIOD_CLOSE_REQUEST,
                FISCAL_PERIOD_CLOSE_REQUEST.FISCAL_PERIOD_ID.eq(key.fiscalPeriodId),
            )

        fun closeLogMetadata(): JsonNode =
            ObjectMapper().readTree(
                dsl
                    .select(FISCAL_PERIOD_TRANSITION_LOG.METADATA_JSONB)
                    .from(FISCAL_PERIOD_TRANSITION_LOG)
                    .where(FISCAL_PERIOD_TRANSITION_LOG.ORGANISATION_ID.eq(key.organisationId))
                    .and(FISCAL_PERIOD_TRANSITION_LOG.ENTITY_ID.eq(key.fiscalPeriodId))
                    .and(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME.eq("CLOSE"))
                    .fetchSingle(FISCAL_PERIOD_TRANSITION_LOG.METADATA_JSONB)
                    ?.data(),
            )

        fun auditMetadata(action: String): JsonNode =
            ObjectMapper().readTree(
                dsl
                    .select(AUDIT_EVENT.METADATA_JSONB)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(key.organisationId))
                    .and(AUDIT_EVENT.ENTITY_ID.eq(key.fiscalPeriodId))
                    .and(AUDIT_EVENT.ACTION.eq(action))
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
                    .fetchSingle(AUDIT_EVENT.METADATA_JSONB)
                    ?.data(),
            )

        fun denied(
            action: String,
            refusalCode: String,
        ): Int =
            dsl
                .select(AUDIT_EVENT.METADATA_JSONB)
                .from(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(key.organisationId))
                .and(AUDIT_EVENT.ENTITY_ID.eq(key.fiscalPeriodId))
                .and(AUDIT_EVENT.ACTION.eq(action))
                .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                .fetch(AUDIT_EVENT.METADATA_JSONB)
                .count { it?.data()?.contains("\"refusalCode\": \"$refusalCode\"") == true }

        /** A manual journal waiting for approval inside the period, which refuses its close. */
        fun pendingManualJournal(): UUID {
            val now = OffsetDateTime.now()
            return dsl
                .insertInto(MANUAL_JOURNAL)
                .set(MANUAL_JOURNAL.ORGANISATION_ID, key.organisationId)
                .set(MANUAL_JOURNAL.TITLE, "Adjustment")
                .set(MANUAL_JOURNAL.NARRATIVE, "Close request guard")
                .set(MANUAL_JOURNAL.STATUS, "PENDING_APPROVAL")
                .set(MANUAL_JOURNAL.POSTING_DATE, FiscalCalendarFixture.PERIOD_START.plusDays(1))
                .set(MANUAL_JOURNAL.CREATED_AT, now)
                .set(MANUAL_JOURNAL.UPDATED_AT, now)
                .returning(MANUAL_JOURNAL.ID)
                .fetchSingle()
                .id!!
        }

        /** The approval's four durable effects, counted for this period. */
        fun probes(): List<AtomicityProbe> =
            listOf(
                AtomicityProbe("closed") { db ->
                    db
                        .fetchCount(
                            ACCOUNTING_FISCAL_PERIOD,
                            ACCOUNTING_FISCAL_PERIOD.ID
                                .eq(key.fiscalPeriodId)
                                .and(ACCOUNTING_FISCAL_PERIOD.STATUS.eq("CLOSED")),
                        ).toLong()
                },
                AtomicityProbe("log[CLOSE]") { db ->
                    db
                        .fetchCount(
                            FISCAL_PERIOD_TRANSITION_LOG,
                            FISCAL_PERIOD_TRANSITION_LOG.ENTITY_ID
                                .eq(key.fiscalPeriodId)
                                .and(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME.eq("CLOSE")),
                        ).toLong()
                },
                AtomicityProbe("audit[close]") { db ->
                    db
                        .fetchCount(
                            AUDIT_EVENT,
                            AUDIT_EVENT.ENTITY_ID
                                .eq(key.fiscalPeriodId)
                                .and(AUDIT_EVENT.ACTION.eq("fiscal_period.close"))
                                .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS")),
                        ).toLong()
                },
                AtomicityProbe("approved") { db ->
                    db
                        .fetchCount(
                            FISCAL_PERIOD_CLOSE_REQUEST,
                            FISCAL_PERIOD_CLOSE_REQUEST.FISCAL_PERIOD_ID
                                .eq(key.fiscalPeriodId)
                                .and(FISCAL_PERIOD_CLOSE_REQUEST.STATUS.eq("APPROVED")),
                        ).toLong()
                },
            )
    }

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        const val REQUIRES_APPROVAL = "accounting.fiscal_period_close_requires_approval"
        const val REQUEST_PENDING = "accounting.fiscal_period_close_request_pending"
        const val SELF_APPROVAL = "accounting.fiscal_period_close_self_approval"
        const val NOT_THE_REQUESTER = "accounting.fiscal_period_close_not_the_requester"
        const val NOT_PENDING = "accounting.fiscal_period_close_request_not_pending"
        const val NOT_FOUND = "accounting.fiscal_period_close_request_not_found"
        const val REASON_REQUIRED = "accounting.fiscal_period_reason_required"
        const val REASON_TOO_LONG = "accounting.fiscal_period_close_reason_too_long"
        const val TRANSITION_NOT_ALLOWED = "accounting.fiscal_period_transition_not_allowed"
        const val MAX_REASON = 500
        const val TIMEOUT_SECONDS = 30L
    }
}
