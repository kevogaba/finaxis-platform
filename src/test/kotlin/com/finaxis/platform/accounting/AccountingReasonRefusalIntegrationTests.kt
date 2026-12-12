package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.PostingRuleFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.manual.AmendManualJournalCommand
import com.finaxis.platform.accounting.application.manual.CreateManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.manual.ManualJournalTransitionCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingReasonRefusals
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Every missing-reason refusal of the posting-rule and manual-journal lifecycles is one independent
 * `DENIED` audit row carrying the refusal code and no text (#389), against PostgreSQL through the
 * production wiring. The GL-account and reconciliation refusals are proved beside their own
 * fixtures, in `GlAccountLifecycleIntegrationTests` and
 * `ControlAccountReconciliationResolutionIntegrationTests`.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountingReasonRefusalIntegrationTests(
    private val rules: PostingRuleService,
    private val manual: ManualJournalService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = PostingRuleFixture(dsl, rules, tenants, schema)
    private val journalsFx = ManualJournalFixture(dsl, manual, tenants, schema)

    @Test
    fun `a reject, cancel or retire without a reason leaves one DENIED row each and no text`() {
        // #389: these three were plain validation refusals that left nothing behind.
        val tenant = fx.provisionTenant("rule-reason-denied")
        val submitted = fx.draftVersion(tenant, from = tenant.businessDate)
        fx.submit(tenant, submitted)
        assertFailsWith<InvalidOperationException> {
            withRequestContext {
                rules.reject(fx.transition(tenant, submitted.id, tenant.checker, reason = " "))
            }
        }
        withRequestContext {
            rules.reject(fx.transition(tenant, submitted.id, tenant.checker, reason = "Redo"))
        }
        assertFailsWith<InvalidOperationException> {
            withRequestContext { rules.cancel(fx.transition(tenant, submitted.id, MAKER)) }
        }
        withRequestContext {
            rules.cancel(fx.transition(tenant, submitted.id, MAKER, reason = "Withdrawn"))
        }
        val active = fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))
        val secondChecker = fx.approver(tenant, "rule-reason-denied-second")
        assertFailsWith<InvalidOperationException> {
            withRequestContext { fx.retire(tenant, active.id, secondChecker, reason = "\t") }
        }

        val code = PostingErrorCodes.POSTING_RULE_REASON_REQUIRED
        val org = tenant.organisationId
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            org,
            AccountingAuditActions.POSTING_RULE_REJECT,
            code,
            submitted.id,
            "Redo",
            "Withdrawn",
        )
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            org,
            AccountingAuditActions.POSTING_RULE_CANCEL_VERSION,
            code,
            submitted.id,
        )
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            org,
            AccountingAuditActions.POSTING_RULE_RETIRE,
            code,
            active.id,
        )
    }

    @Test
    fun `a blank draft title or narrative leaves one DENIED row per act and no text`() {
        // #389: each of these was a plain refusal that left nothing behind.
        val tenant = journalsFx.provisionTenant("manual-reason-denied")
        val maker = ManualJournalFixture.MAKER
        val typedReference = "DOC-389-refused"

        assertFailsWith<InvalidOperationException> {
            journalsFx.inContext(tenant, maker) {
                manual.create(
                    CreateManualJournalCommand(
                        journalsFx.context(tenant, maker),
                        journalsFx
                            .content(tenant, "10.00", externalReference = typedReference)
                            .copy(narrative = "  "),
                    ),
                )
            }
        }
        val draft = journalsFx.create(tenant, maker, "10.00")
        assertFailsWith<InvalidOperationException> {
            journalsFx.inContext(tenant, maker) {
                manual.amend(
                    AmendManualJournalCommand(
                        journalsFx.context(tenant, maker),
                        draft.id,
                        journalsFx.currentRowVersion(tenant, draft.id),
                        journalsFx.content(
                            tenant,
                            "12.00",
                            title = "\t",
                            externalReference = typedReference,
                        ),
                    ),
                )
            }
        }

        val code = PostingErrorCodes.MANUAL_JOURNAL_REASON_REQUIRED
        val org = tenant.organisationId
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            org,
            AccountingAuditActions.JOURNAL_CREATE_MANUAL,
            code,
            null,
            typedReference,
        )
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            org,
            AccountingAuditActions.JOURNAL_AMEND_MANUAL,
            code,
            draft.id,
            typedReference,
        )
    }

    @Test
    fun `a rejection without a reason leaves one DENIED row and no text`() {
        // #389: a plain refusal that left nothing behind.
        val tenant = journalsFx.provisionTenant("manual-reject-denied")
        val draft = journalsFx.create(tenant, ManualJournalFixture.MAKER, "10.00")
        journalsFx.submit(tenant, ManualJournalFixture.MAKER, draft.id)

        assertFailsWith<InvalidOperationException> {
            journalsFx.inContext(tenant, tenant.checker) {
                manual.reject(
                    ManualJournalTransitionCommand(
                        journalsFx.context(tenant, tenant.checker),
                        draft.id,
                        " ",
                    ),
                )
            }
        }

        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            tenant.organisationId,
            AccountingAuditActions.JOURNAL_REJECT,
            PostingErrorCodes.MANUAL_JOURNAL_REASON_REQUIRED,
            draft.id,
        )
    }

    @Test
    fun `a rejection reason over 500 characters leaves one DENIED row and changes nothing`() {
        // The one shared cap (AccountingControls.requireReason); the exception maps to a 422.
        val tenant = journalsFx.provisionTenant("manual-reject-too-long")
        val draft = journalsFx.create(tenant, ManualJournalFixture.MAKER, "10.00")
        journalsFx.submit(tenant, ManualJournalFixture.MAKER, draft.id)
        val tooLong = "r".repeat(AccountingControls.MAX_REASON_LENGTH + 1)

        val refused =
            assertFailsWith<InvalidOperationException> {
                journalsFx.inContext(tenant, tenant.checker) {
                    manual.reject(
                        ManualJournalTransitionCommand(
                            journalsFx.context(tenant, tenant.checker),
                            draft.id,
                            tooLong,
                        ),
                    )
                }
            }

        assertEquals(PostingErrorCodes.REASON_TOO_LONG, refused.code)
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            tenant.organisationId,
            AccountingAuditActions.JOURNAL_REJECT,
            PostingErrorCodes.REASON_TOO_LONG,
            draft.id,
            tooLong,
        )
        // Unchanged: still submitted, so a bounded reason still rejects it.
        journalsFx.inContext(tenant, tenant.checker) {
            manual.reject(
                ManualJournalTransitionCommand(
                    journalsFx.context(tenant, tenant.checker),
                    draft.id,
                    "Too vague",
                ),
            )
        }
    }

    @Test
    fun `an optional submit or cancel reason over 500 characters leaves one DENIED row each`() {
        // AccountingControls.boundReason: an optional reason is capped too, and its refusal
        // names an action in AccountingAuditActions.ALL, or the DENIED row could not be built.
        val tenant = journalsFx.provisionTenant("manual-optional-too-long")
        val draft = journalsFx.create(tenant, ManualJournalFixture.MAKER, "10.00")
        val tooLong = "r".repeat(AccountingControls.MAX_REASON_LENGTH + 1)
        val command =
            ManualJournalTransitionCommand(
                journalsFx.context(tenant, ManualJournalFixture.MAKER),
                draft.id,
                tooLong,
            )

        val submitRefused =
            assertFailsWith<InvalidOperationException> {
                journalsFx.inContext(tenant, ManualJournalFixture.MAKER) { manual.submit(command) }
            }
        val cancelRefused =
            assertFailsWith<InvalidOperationException> {
                journalsFx.inContext(tenant, ManualJournalFixture.MAKER) { manual.cancel(command) }
            }

        assertEquals(PostingErrorCodes.REASON_TOO_LONG, submitRefused.code)
        assertEquals(PostingErrorCodes.REASON_TOO_LONG, cancelRefused.code)
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            tenant.organisationId,
            AccountingAuditActions.JOURNAL_SUBMIT,
            PostingErrorCodes.REASON_TOO_LONG,
            draft.id,
            tooLong,
        )
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            tenant.organisationId,
            AccountingAuditActions.JOURNAL_CANCEL,
            PostingErrorCodes.REASON_TOO_LONG,
            draft.id,
            tooLong,
        )
        // Unchanged: still a draft, so its maker can still submit it.
        journalsFx.submit(tenant, ManualJournalFixture.MAKER, draft.id)
    }
}
