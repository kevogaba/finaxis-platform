package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingReasonRefusals
import com.finaxis.platform.accounting.support.PostingMeterReads
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import io.micrometer.core.instrument.MeterRegistry
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/**
 * The reversal's refusals against PostgreSQL through the production wiring (#43): the poster's
 * own reversal, a reversal of a reversal, a missing reason or permission, a closed or backdated
 * period, and a mismatched context or an overlong reason.
 *
 * Split out of [JournalReversalIntegrationTests], which keeps what a reversal writes;
 * [JournalReversalAtMostOnceIntegrationTests] holds the at-most-once scenarios.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JournalReversalControlsIntegrationTests(
    private val postingService: PostingService,
    private val dsl: DSLContext,
    private val meterRegistry: MeterRegistry,
    postings: PostingTransactionBoundary,
    engine: PostingEngine,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        JournalReversalFixture(
            dsl,
            engine,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
            postings,
        )

    @Test
    fun `the actor who posted a journal cannot reverse it`() {
        val tenant = fx.provisionTenant("reversal-self")
        val original = fx.postOriginal(tenant)
        fx.grantDirectly(
            tenant.organisationId,
            JournalReversalFixture.MAKER,
            AccountingPermissions.JOURNAL_REVERSE,
        )

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                fx.inContext(tenant, JournalReversalFixture.MAKER) {
                    postingService.reverse(
                        fx.command(tenant, original.journalEntryId, reason = "Oops"),
                    )
                }
            }

        assertEquals(PostingErrorCodes.JOURNAL_SELF_REVERSAL, failure.code)
        assertEquals(0, fx.reversalsOf(tenant, original.journalEntryId))
    }

    @Test
    fun `a self-reversal records rejected reversal_refused, counted once`() {
        val tenant = fx.provisionTenant("reversal-self-meter")
        val original = fx.postOriginal(tenant)
        fx.grantDirectly(
            tenant.organisationId,
            JournalReversalFixture.MAKER,
            AccountingPermissions.JOURNAL_REVERSE,
        )
        val attempts = PostingMeterReads.attempts(meterRegistry, "reversal", "rejected")
        val refused = PostingMeterReads.rejections(meterRegistry, "reversal", "reversal_refused")

        assertFailsWith<ForbiddenOperationException> {
            fx.inContext(tenant, JournalReversalFixture.MAKER) {
                postingService.reverse(
                    fx.command(tenant, original.journalEntryId, reason = "Oops"),
                )
            }
        }

        assertEquals(
            attempts + 1,
            PostingMeterReads.attempts(meterRegistry, "reversal", "rejected"),
        )
        assertEquals(
            refused + 1,
            PostingMeterReads.rejections(meterRegistry, "reversal", "reversal_refused"),
        )
    }

    @Test
    fun `a reversal refused by a closed period is counted by the engine once, not as refused`() {
        val tenant = fx.provisionTenant("reversal-closed-meter")
        val original = fx.postOriginal(tenant)
        fx.setPeriodStatus(tenant, "CLOSED")
        val attempts = PostingMeterReads.attempts(meterRegistry, "reversal", "rejected")
        val closed = PostingMeterReads.rejections(meterRegistry, "reversal", "period_closed")
        val refused = PostingMeterReads.rejections(meterRegistry, "reversal", "reversal_refused")

        val failure =
            assertFailsWith<ConflictException> {
                fx.inContext(tenant, tenant.checker) {
                    postingService.reverse(
                        fx.command(tenant, original.journalEntryId, reason = "Late"),
                    )
                }
            }

        assertEquals(PostingErrorCodes.PERIOD_CLOSED, failure.code)
        assertEquals(
            attempts + 1,
            PostingMeterReads.attempts(meterRegistry, "reversal", "rejected"),
        )
        assertEquals(
            closed + 1,
            PostingMeterReads.rejections(meterRegistry, "reversal", "period_closed"),
        )
        assertEquals(
            refused,
            PostingMeterReads.rejections(meterRegistry, "reversal", "reversal_refused"),
        )
    }

    @Test
    fun `a reversal cannot be reversed, and a reason and the permission are required`() {
        val tenant = fx.provisionTenant("reversal-controls")
        val original = fx.postOriginal(tenant)
        val reversal =
            fx.inContext(tenant, tenant.checker) {
                postingService.reverse(
                    fx.command(tenant, original.journalEntryId, reason = "First"),
                )
            }

        val reversalOfReversal =
            assertFailsWith<InvalidOperationException> {
                fx.inContext(tenant, tenant.checker) {
                    postingService.reverse(
                        fx.command(tenant, reversal.journalEntryId, reason = "Undo"),
                    )
                }
            }
        assertEquals(PostingErrorCodes.REVERSAL_NOT_REVERSIBLE, reversalOfReversal.code)

        val another = fx.postOriginal(tenant, reference = "dep-2")
        listOf("", "   ").forEach { reason ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    fx.inContext(tenant, tenant.checker) {
                        postingService.reverse(
                            fx.command(tenant, another.journalEntryId, reason = reason),
                        )
                    }
                }
            assertEquals(PostingErrorCodes.REVERSAL_REASON_REQUIRED, failure.code)
        }

        assertFailsWith<ForbiddenOperationException> {
            fx.inContext(tenant, JournalReversalFixture.STRANGER) {
                postingService.reverse(
                    fx.command(tenant, another.journalEntryId, reason = "No rights"),
                )
            }
        }
        assertEquals(0, fx.reversalsOf(tenant, another.journalEntryId))
    }

    @Test
    fun `a closed period refuses a reversal and a backdated one needs break-glass authority`() {
        // The original is posted the day before the month's end and the reversal attempted on the
        // month's end, backdated to the original's own date: a day earlier than the business date,
        // so break-glass applies, and not earlier than the original, so the date-order rule of
        // #357 does not answer first. Both days are inside the period the fixture opened.
        val provisioned = fx.provisionTenant("reversal-period")
        val monthEnd =
            provisioned.businessDate.withDayOfMonth(provisioned.businessDate.lengthOfMonth())
        setBusinessDate(provisioned, monthEnd.minusDays(1))
        val original = fx.postOriginal(provisioned)
        setBusinessDate(provisioned, monthEnd)
        val tenant = provisioned.copy(businessDate = monthEnd)

        fx.setPeriodStatus(tenant, "CLOSED")
        val closed =
            assertFailsWith<ConflictException> {
                fx.inContext(tenant, tenant.checker) {
                    postingService.reverse(
                        fx.command(tenant, original.journalEntryId, reason = "Late"),
                    )
                }
            }
        assertEquals(PostingErrorCodes.PERIOD_CLOSED, closed.code)
        fx.setPeriodStatus(tenant, "OPEN")

        // Backdating the reversal by a day inside the open period needs journal.post_prior_period,
        // which the checker does not hold - the engine's period resolver enforces it unchanged.
        val backdated =
            assertFailsWith<ForbiddenOperationException> {
                fx.inContext(tenant, tenant.checker) {
                    postingService.reverse(
                        fx.command(
                            tenant,
                            original.journalEntryId,
                            reason = "Backdated",
                            dates =
                                PostingDateRequest(
                                    postingDate = tenant.businessDate.minusDays(1),
                                ),
                        ),
                    )
                }
            }
        assertNotNull(backdated)
        assertEquals(0, fx.reversalsOf(tenant, original.journalEntryId))
    }

    @Test
    fun `a mismatched context is refused before the journal is read, and the reason is bounded`() {
        val tenant = fx.provisionTenant("reversal-context")
        val other = fx.provisionTenant("reversal-context-other")
        val original = fx.postOriginal(tenant)

        // Claiming another tenant must not be answerable from the difference between
        // "no such journal" and "already reversed": the context is reconciled first.
        val crossTenant =
            assertFailsWith<ForbiddenOperationException> {
                fx.inContext(tenant, tenant.checker) {
                    postingService.reverse(
                        ReversePostingCommand(
                            context =
                                AccountingContext(
                                    other.organisationId,
                                    other.branchId,
                                    tenant.checker,
                                ),
                            originalJournalEntryId = original.journalEntryId,
                            reason = "Probing",
                            dates = PostingDateRequest(),
                        ),
                    )
                }
            }
        assertEquals(PostingErrorCodes.CONTEXT_MISMATCH, crossTenant.code)

        val tooLong =
            assertFailsWith<InvalidOperationException> {
                fx.inContext(tenant, tenant.checker) {
                    postingService.reverse(
                        fx.command(tenant, original.journalEntryId, reason = "x".repeat(501)),
                    )
                }
            }
        assertEquals(PostingErrorCodes.REVERSAL_REASON_TOO_LONG, tooLong.code)
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            tenant.organisationId,
            AccountingAuditActions.JOURNAL_REVERSE,
            PostingErrorCodes.REVERSAL_REASON_TOO_LONG,
            original.journalEntryId,
        )
        assertEquals(0, fx.reversalsOf(tenant, original.journalEntryId))
    }

    private fun setBusinessDate(
        tenant: JournalReversalFixture.Tenant,
        date: LocalDate,
    ) {
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .set(BUSINESS_DATE.ROW_VERSION, BUSINESS_DATE.ROW_VERSION.plus(1))
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
            .execute()
    }
}
