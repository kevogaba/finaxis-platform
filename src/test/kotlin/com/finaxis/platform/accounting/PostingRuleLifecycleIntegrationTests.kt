package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.PostingRuleFixture.Companion.MAKER
import com.finaxis.platform.accounting.PostingRuleFixture.Companion.STRANGER
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.AmendPostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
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
 * Posting-rule lifecycle and maker-checker against PostgreSQL (#45): submission, approval by
 * another actor, supersession, rejection, stale amendment, authorship, cancellation, retirement
 * and the permission gates.
 *
 * Deterministic resolution, and the first product-style posting resolved by an approved rule,
 * are in [PostingRuleResolutionIntegrationTests]; the locks that keep an approval or a retirement
 * from interleaving with a business-date advance are in [PostingRuleLockingIntegrationTests].
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleLifecycleIntegrationTests(
    private val rules: PostingRuleService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        PostingRuleFixture(
            dsl,
            rules,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
        )

    @Test
    fun `a submitted version is approved by another actor, activated, and leaves history`() {
        val tenant = fx.provisionTenant("rule-lifecycle")
        val version = fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(1))

        fx.submit(tenant, version)
        val selfApproval =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { rules.approve(fx.transition(tenant, version.id, MAKER)) }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_SELF_APPROVAL, selfApproval.code)

        val approved =
            withRequestContext { rules.approve(fx.transition(tenant, version.id, tenant.checker)) }

        assertEquals(PostingRuleVersionStatus.ACTIVE, approved.status)
        assertEquals(listOf("SUBMIT", "APPROVE"), fx.transitionNames(tenant, version.id))
        assertEquals(
            listOf("posting_rule.approve", "posting_rule.create", "posting_rule.create_version"),
            fx.auditActions(tenant),
        )
        assertEquals(
            listOf("posting_rule.approve"),
            fx.deniedActions(tenant),
            "the refused self-approval is recorded DENIED (#364)",
        )
        // The CRITICAL row says what is being activated and when it takes effect (#365, RUL-17):
        // identifiers, a date and a count, so a checker or auditor need not read a transition log.
        assertEquals(
            mapOf(
                "effectiveFrom" to version.effectiveFrom.toString(),
                "postingRuleId" to tenant.ruleId.toString(),
                "versionNumber" to 1,
            ),
            fx.auditMetadata(tenant, "posting_rule.approve"),
        )
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId)
    }

    @Test
    fun `an approved version is immutable and a later successor supersedes it without overlap`() {
        val tenant = fx.provisionTenant("rule-supersede")
        val first =
            fx.activate(
                tenant,
                fx.draftVersion(tenant, from = tenant.businessDate.minusYears(1)),
            )

        val frozen =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    rules.amendDraft(
                        AmendPostingRuleVersionCommand(
                            tenant.organisationId,
                            MAKER,
                            first.id,
                            tenant.businessDate,
                            first.rowVersion,
                            fx.legs(tenant),
                        ),
                    )
                }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_VERSION_NOT_EDITABLE, frozen.code)

        // A successor takes effect on a date that has not been governed yet (#365): the head keeps
        // every date up to the day before, today included.
        val takesEffect = tenant.businessDate.plusDays(10)
        val second =
            fx.activate(tenant, fx.draftVersion(tenant, from = takesEffect, feeShare = "10"))

        val history =
            withRequestContext { rules.getVersion(tenant.organisationId, first.id, MAKER) }
        assertEquals(PostingRuleVersionStatus.SUPERSEDED, history.status)
        assertEquals(takesEffect.minusDays(1), history.effectiveTo)
        assertEquals(PostingRuleVersionStatus.ACTIVE, second.status)
        assertNull(second.effectiveTo)

        // A successor that would start before the current head began is refused: closing the head
        // would leave the dates it governed with no version.
        val tooEarly =
            assertFailsWith<ConflictException> {
                fx.activate(
                    tenant,
                    fx.draftVersion(tenant, from = tenant.businessDate.minusYears(2)),
                )
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_WINDOW_INVALID, tooEarly.code)
    }

    @Test
    fun `rejection returns a version to draft with a reason, and one-sided legs cannot submit`() {
        val tenant = fx.provisionTenant("rule-reject")
        val version = fx.draftVersion(tenant, from = tenant.businessDate)
        fx.submit(tenant, version)

        assertFailsWith<InvalidOperationException> {
            withRequestContext { rules.reject(fx.transition(tenant, version.id, tenant.checker)) }
        }
        val rejected =
            withRequestContext {
                rules.reject(
                    fx.transition(tenant, version.id, tenant.checker, reason = "Wrong fee account"),
                )
            }
        assertEquals(PostingRuleVersionStatus.DRAFT, rejected.status)
        assertEquals("Wrong fee account", rejected.statusReason)

        withRequestContext {
            rules.amendDraft(
                AmendPostingRuleVersionCommand(
                    tenant.organisationId,
                    MAKER,
                    version.id,
                    tenant.businessDate,
                    rejected.rowVersion,
                    fx.legs(tenant).filter { it.side == PostingSide.DEBIT },
                ),
            )
        }
        val oneSided =
            assertFailsWith<InvalidOperationException> {
                fx.submit(tenant, version)
            }
        assertEquals("accounting.posting_rule_legs_one_sided", oneSided.code)
    }

    @Test
    fun `a draft amendment prepared against an earlier view is refused, not applied`() {
        val tenant = fx.provisionTenant("rule-stale-amend")
        val version = fx.draftVersion(tenant, from = tenant.businessDate)

        fun amend(
            rowVersion: Long,
            feeShare: String?,
        ) = withRequestContext {
            rules.amendDraft(
                AmendPostingRuleVersionCommand(
                    tenant.organisationId,
                    MAKER,
                    version.id,
                    tenant.businessDate.plusDays(1),
                    rowVersion,
                    fx.legs(tenant, feeShare),
                ),
            )
        }

        // Two edits prepared from the same read: the first lands and moves the row version on.
        val first = amend(version.rowVersion, feeShare = "10")
        assertEquals(version.rowVersion + 1, first.rowVersion)
        val stale =
            assertFailsWith<ConflictException> { amend(version.rowVersion, feeShare = null) }
        assertEquals(PostingErrorCodes.POSTING_RULE_VERSION_STALE, stale.code)

        val after = fx.version(tenant, version.id)
        assertEquals(first.rowVersion, after.rowVersion, "a refused amendment writes nothing")
        assertEquals(
            3,
            withRequestContext { fx.preview(tenant, version.id, "100.00") }.legs.size,
            "the first maker's three legs survive; the stale two-leg set never replaced them",
        )

        // Re-read and retried, the same edit is admitted.
        assertEquals(first.rowVersion + 1, amend(after.rowVersion, feeShare = null).rowVersion)
    }

    @Test
    fun `only a version's author amends or submits it, and the author can never approve it`() {
        val tenant = fx.provisionTenant("rule-author")
        val version = fx.draftVersion(tenant, from = tenant.businessDate)
        val colleague = fx.approver(tenant, "rule-author-colleague")

        val amendByOther =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    rules.amendDraft(
                        AmendPostingRuleVersionCommand(
                            tenant.organisationId,
                            colleague,
                            version.id,
                            tenant.businessDate,
                            version.rowVersion,
                            fx.legs(tenant, feeShare = "10"),
                        ),
                    )
                }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_NOT_THE_MAKER, amendByOther.code)

        // Another holder of posting_rule.submit cannot submit it on the author's behalf, which is
        // what would have made the author eligible to approve the legs they wrote.
        val submitByOther =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    rules.submit(fx.submission(tenant, version.id, colleague))
                }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_NOT_THE_MAKER, submitByOther.code)
        assertEquals(PostingRuleVersionStatus.DRAFT, fx.version(tenant, version.id).status)

        // A version another actor submitted before the author guard existed: the approval still
        // refuses its author, not merely its submitter.
        fx.submit(tenant, version)
        dsl
            .update(POSTING_RULE_VERSION)
            .set(POSTING_RULE_VERSION.CREATED_BY, tenant.checker)
            .where(POSTING_RULE_VERSION.ID.eq(version.id))
            .execute()
        val authorApproval =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    rules.approve(
                        fx.transition(tenant, version.id, tenant.checker),
                    )
                }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_SELF_APPROVAL, authorApproval.code)
        assertEquals(
            PostingRuleVersionStatus.PENDING_APPROVAL,
            fx.version(tenant, version.id).status,
        )

        val approved =
            withRequestContext { rules.approve(fx.transition(tenant, version.id, colleague)) }
        assertEquals(PostingRuleVersionStatus.ACTIVE, approved.status)
    }

    @Test
    fun `retirement cannot backdate a cutoff before the business date`() {
        val tenant = fx.provisionTenant("rule-retire-backdated")
        val version =
            fx.activate(
                tenant,
                fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(2)),
            )
        val retirer = fx.approver(tenant, "rule-retire-backdated")

        val backdated =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    fx.retire(
                        tenant,
                        version.id,
                        retirer,
                        effectiveTo = tenant.businessDate.minusDays(1),
                    )
                }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_WINDOW_INVALID, backdated.code)
        val untouched = fx.version(tenant, version.id)
        assertEquals(PostingRuleVersionStatus.ACTIVE, untouched.status)
        assertNull(untouched.effectiveTo)
        assertEquals(
            version.id,
            withRequestContext {
                fx.dryRun(tenant, "10.00", tenant.businessDate.minusDays(1))
            }.postingRuleVersionId,
            "yesterday is still governed, so a prior-day correction can still be posted",
        )

        val retired = withRequestContext { fx.retire(tenant, version.id, retirer) }
        assertEquals(tenant.businessDate, retired.effectiveTo)
    }

    @Test
    fun `a draft is cancelled by its author, or recovered by a checker, and frees its rule`() {
        val tenant = fx.provisionTenant("rule-cancel")
        val draft = fx.draftVersion(tenant, from = tenant.businessDate)

        // SEC-08 (#364): the permission comes before the reason, the lookup and the row lock, so
        // a caller holding neither cancelling code learns nothing - not that a reason is needed,
        // and not whether a version id exists.
        listOf(draft.id, UUID.randomUUID()).forEach { versionId ->
            val unauthorised =
                assertFailsWith<ForbiddenOperationException> {
                    withRequestContext {
                        rules.cancel(fx.transition(tenant, versionId, STRANGER))
                    }
                }
            assertEquals("Missing permission: posting_rule.approve.", unauthorised.message)
        }

        val noReason =
            assertFailsWith<InvalidOperationException> {
                withRequestContext { rules.cancel(fx.transition(tenant, draft.id, MAKER)) }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_REASON_REQUIRED, noReason.code)
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext {
                rules.cancel(fx.transition(tenant, draft.id, STRANGER, reason = "Not mine"))
            }
        }

        val cancelled =
            withRequestContext {
                rules.cancel(fx.transition(tenant, draft.id, MAKER, reason = "Wrong event"))
            }
        assertEquals(PostingRuleVersionStatus.CANCELLED, cancelled.status)
        assertEquals("Wrong event", cancelled.statusReason)
        assertEquals(listOf("CANCEL"), fx.transitionNames(tenant, draft.id))
        assertTrue("posting_rule.cancel_version" in fx.auditActions(tenant))

        // An orphan: its author is someone who can no longer act on it. A checker withdraws it,
        // and the rule's next version can be started again.
        val orphan = fx.draftVersion(tenant, from = tenant.businessDate)
        dsl
            .update(POSTING_RULE_VERSION)
            .set(POSTING_RULE_VERSION.CREATED_BY, STRANGER)
            .where(POSTING_RULE_VERSION.ID.eq(orphan.id))
            .execute()
        val recovered =
            withRequestContext {
                rules.cancel(
                    fx.transition(tenant, orphan.id, tenant.checker, reason = "Author left"),
                )
            }
        assertEquals(PostingRuleVersionStatus.CANCELLED, recovered.status)
        val next = fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))
        assertEquals(PostingRuleVersionStatus.ACTIVE, next.status)

        val terminal =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    rules.cancel(fx.transition(tenant, next.id, MAKER, reason = "Too late"))
                }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_TRANSITION_NOT_ALLOWED, terminal.code)
    }

    @Test
    fun `every operation is permission gated and a duplicate selector is a conflict`() {
        val tenant = fx.provisionTenant("rule-permissions")

        assertFailsWith<ForbiddenOperationException> {
            fx.createRule(tenant, "X", actor = STRANGER)
        }
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext {
                fx.dryRun(tenant, "1.00", tenant.businessDate, actor = STRANGER)
            }
        }
        val duplicate = assertFailsWith<ApplicationException> { fx.createRule(tenant, "AGAIN") }
        assertEquals(PostingErrorCodes.POSTING_RULE_DUPLICATE, duplicate.code)
    }

    @Test
    fun `retirement closes the window, needs a different actor and a reason, and is audited`() {
        val tenant = fx.provisionTenant("rule-retire")
        val version = fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))

        val noReason =
            assertFailsWith<InvalidOperationException> {
                withRequestContext { fx.retire(tenant, version.id, tenant.checker, reason = null) }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_REASON_REQUIRED, noReason.code)

        // The actor who approved the version cannot also retire it.
        val selfRetire =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { fx.retire(tenant, version.id, tenant.checker) }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_SELF_APPROVAL, selfRetire.code)

        val secondChecker = fx.approver(tenant, "rule-retire-second")
        val retired = withRequestContext { fx.retire(tenant, version.id, secondChecker) }
        assertEquals(PostingRuleVersionStatus.RETIRED, retired.status)
        assertEquals(tenant.businessDate, retired.effectiveTo)
        assertTrue(
            "posting_rule.retire" in fx.auditActions(tenant),
            "retirement can stop a product posting, so it is audited in its own right",
        )
        // The reason is in the version's transition log (posting_rule.view reads it there); the
        // audit row names the version and carries no reason (#366).
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, "Product withdrawn")

        // The day after the cutoff no version governs the event any more.
        val unresolved =
            assertFailsWith<InvalidOperationException> {
                withRequestContext { fx.dryRun(tenant, "10.00", tenant.businessDate.plusDays(1)) }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_NOT_FOUND, unresolved.code)
    }
}
