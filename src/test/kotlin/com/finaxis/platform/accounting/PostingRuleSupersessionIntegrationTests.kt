package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.PostingRuleFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Approving a version never reassigns a date that has already been governed (#365, RUL-01).
 *
 * Until then approval closed the head's window the day before the successor's `effective_from`
 * however far back that was, and a test asserted it. Retirement alone was held to the business
 * date. These tests pin the refusal, its boundary (a successor starts after the business date, as
 * a retirement keeps it), and the other way a date is reassigned - a version that closes no head
 * but starts back inside a stretch another rule has been answering;
 * [PostingRuleLifecycleIntegrationTests], [PostingRuleResolutionIntegrationTests] and
 * [PostingRuleLockingIntegrationTests] own the rest of the lifecycle and
 * [PostingRuleVersionWindowProofIntegrationTests] the detector for what the guards prevent.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleSupersessionIntegrationTests(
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

    /**
     * RUL-01 (#365). Approving a successor with a past `effective_from` used to close the head's
     * window the day before it - a month back - so dates already posted under the head were
     * governed by the successor, while `posting_request.posting_rule_version_id` still named the
     * head. Only retirement was held to the business date.
     */
    @Test
    fun `a successor taking effect before the business date is refused and rewrites nothing`() {
        val tenant = fx.provisionTenant("rule-retroactive")
        val first =
            fx.activate(
                tenant,
                fx.draftVersion(tenant, from = tenant.businessDate.minusYears(1)),
            )
        val retroactive =
            fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(1), feeShare = "10")
        fx.submit(tenant, retroactive)

        val outcome =
            runCatching {
                withRequestContext {
                    rules.approve(fx.transition(tenant, retroactive.id, tenant.checker))
                }
            }.exceptionOrNull()
        val head = fx.version(tenant, first.id)

        assertNotNull(
            outcome,
            "a retroactive successor was approved and the head now ends ${head.effectiveTo} " +
                "(${head.status}): dates already posted under it belong to the successor",
        )
        val refused = assertIs<InvalidOperationException>(outcome)
        assertEquals(PostingErrorCodes.POSTING_RULE_WINDOW_INVALID, refused.code)
        assertEquals(PostingRuleVersionStatus.ACTIVE, head.status)
        assertNull(head.effectiveTo, "the head keeps its open window")
        assertEquals(
            PostingRuleVersionStatus.PENDING_APPROVAL,
            fx.version(tenant, retroactive.id).status,
            "a refused approval leaves the successor where the checker found it",
        )
        assertEquals(listOf("SUBMIT", "APPROVE"), fx.transitionNames(tenant, first.id))
        assertEquals(
            first.id,
            withRequestContext {
                fx.dryRun(tenant, "100.00", tenant.businessDate.minusMonths(1))
            }.postingRuleVersionId,
            "last month is still resolved by the version that governed it",
        )
    }

    /**
     * The boundary matches retirement's (#365): the version a successor closes keeps the business
     * date, so a successor may take effect on the day after it and not on it. Approved on the day,
     * it would hand today's postings to the successor while their requests still name the head.
     */
    @Test
    fun `a successor must start after the business date and the head keeps that day`() {
        val tenant = fx.provisionTenant("rule-boundary")
        val first =
            fx.activate(
                tenant,
                fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(1)),
            )
        val onTheDay = fx.draftVersion(tenant, from = tenant.businessDate, feeShare = "10")
        fx.submit(tenant, onTheDay)

        val refused =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    rules.approve(fx.transition(tenant, onTheDay.id, tenant.checker))
                }
            }

        assertEquals(PostingErrorCodes.POSTING_RULE_WINDOW_INVALID, refused.code)
        assertNull(fx.version(tenant, first.id).effectiveTo, "the head keeps its open window")
        withRequestContext {
            rules.reject(fx.transition(tenant, onTheDay.id, tenant.checker, reason = "Too early"))
            rules.cancel(fx.transition(tenant, onTheDay.id, MAKER, reason = "Start tomorrow"))
        }
        val nextDay =
            fx.activate(
                tenant,
                fx.draftVersion(
                    tenant,
                    from = tenant.businessDate.plusDays(1),
                    feeShare = "10",
                ),
            )

        assertEquals(PostingRuleVersionStatus.ACTIVE, nextDay.status)
        assertEquals(
            tenant.businessDate,
            fx.version(tenant, first.id).effectiveTo,
            "the head still governs the business date, exactly as a retirement on it would",
        )
        assertEquals(
            listOf(first.id, nextDay.id),
            withRequestContext {
                listOf(tenant.businessDate, tenant.businessDate.plusDays(1)).map {
                    fx.dryRun(tenant, "100.00", it).postingRuleVersionId
                }
            },
        )
    }

    /**
     * A version that closes no head can still reassign dates (#365). The specific rule's head was
     * retired, so the generic rule has been answering its postings since; a new version of the
     * specific rule starting back inside that stretch would take those dates over again, and a
     * re-post, correction or dry run for them would answer with other legs. The window proof cannot
     * see it - the generic rule's window still covers the dates - so approval refuses it.
     */
    @Test
    fun `a version that closes no head cannot take back dates another rule has governed`() {
        val tenant = fx.provisionTenant("rule-reassign")
        val d0 = tenant.businessDate
        val generic = fx.activate(tenant, fx.draftVersion(tenant, from = d0.minusMonths(2)))
        val specific = fx.createRule(tenant, "SPECIFIC", productClass = SAVINGS_REGULAR)
        val head = fx.activate(tenant, fx.draftVersion(tenant, from = d0, rule = specific))
        withRequestContext {
            fx.retire(tenant, head.id, fx.approver(tenant, "rule-reassign"), effectiveTo = d0)
        }
        advanceBusinessDate(tenant, d0.plusDays(TEN))
        val reaching = fx.draftVersion(tenant, from = d0.plusDays(3), rule = specific)
        fx.submit(tenant, reaching)

        val outcome =
            runCatching {
                withRequestContext {
                    rules.approve(fx.transition(tenant, reaching.id, tenant.checker))
                }
            }.exceptionOrNull()

        assertNotNull(
            outcome,
            "the version was approved: ${d0.plusDays(
                3,
            )} to ${d0.plusDays(TEN - 1)} now resolve to " +
                "the specific rule although the generic rule posted them",
        )
        assertEquals(
            PostingErrorCodes.POSTING_RULE_WINDOW_INVALID,
            assertIs<InvalidOperationException>(outcome).code,
        )
        assertEquals(
            PostingRuleVersionStatus.PENDING_APPROVAL,
            fx.version(tenant, reaching.id).status,
        )
        assertEquals(
            generic.id,
            withRequestContext { dryRun(tenant, d0.plusDays(5)) },
            "the dates in between are still answered by the rule that governed them",
        )

        // Starting on the business date reassigns nothing that has happened: admitted.
        withRequestContext {
            rules.reject(fx.transition(tenant, reaching.id, tenant.checker, reason = "Too early"))
            rules.cancel(fx.transition(tenant, reaching.id, MAKER, reason = "Start today"))
        }
        val today =
            fx.activate(
                tenant,
                fx.draftVersion(tenant, from = d0.plusDays(TEN), rule = specific),
            )
        assertEquals(PostingRuleVersionStatus.ACTIVE, today.status)
    }

    @Test
    fun `a first version cannot start in the past while another rule covers the window`() {
        val tenant = fx.provisionTenant("rule-first-past")
        // The control: nothing else governs, so a first version may still start in the past.
        val generic =
            fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(1)))
        assertEquals(PostingRuleVersionStatus.ACTIVE, generic.status)
        val past =
            fx.draftVersion(
                tenant,
                from = tenant.businessDate.minusDays(TEN),
                rule = fx.createRule(tenant, "SPECIFIC", productClass = SAVINGS_REGULAR),
            )
        fx.submit(tenant, past)

        val refused =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    rules.approve(fx.transition(tenant, past.id, tenant.checker))
                }
            }

        assertEquals(PostingErrorCodes.POSTING_RULE_WINDOW_INVALID, refused.code)
        assertEquals(
            generic.id,
            withRequestContext { dryRun(tenant, tenant.businessDate.minusDays(5)) },
        )
    }

    @Test
    fun `another rule that governs no past date does not stop a first version starting there`() {
        val tenant = fx.provisionTenant("rule-first-past-clear")
        // Approved, but only from next week: it has governed nothing, so nothing is reassigned.
        fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate.plusDays(7)))
        fx.createRule(tenant, "VERSIONLESS", productClass = "LOANS:TERM")

        val past =
            fx.activate(
                tenant,
                fx.draftVersion(
                    tenant,
                    from = tenant.businessDate.minusDays(TEN),
                    rule = fx.createRule(tenant, "SPECIFIC", productClass = SAVINGS_REGULAR),
                ),
            )

        assertEquals(PostingRuleVersionStatus.ACTIVE, past.status)
    }

    private fun dryRun(
        tenant: PostingRuleFixture.Tenant,
        postingDate: LocalDate,
    ): UUID =
        rules
            .dryRun(
                PostingRuleDryRunCommand(
                    fx.context(tenant, MAKER),
                    fx.intent("100.00", productClass = SAVINGS_REGULAR),
                    postingDate,
                ),
            ).postingRuleVersionId

    private fun advanceBusinessDate(
        tenant: PostingRuleFixture.Tenant,
        to: LocalDate,
    ) {
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, to)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
            .execute()
    }

    private companion object {
        const val SAVINGS_REGULAR = "SAVINGS:REGULAR"
        const val TEN = 10L
    }
}
