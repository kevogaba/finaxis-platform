package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.UpdateGlAccountCommand
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The chart of accounts' separation of duties after #364 (COA-03, COA-05, COA-11).
 *
 * An approver must have written none of what they approve: a `DRAFT` is amended and submitted by
 * its author alone, the author never approves, an approval needs a recorded submission, the
 * system-actor sentinel neither approves nor deactivates, and every such refusal leaves a `DENIED`
 * audit row that the refusal's rollback does not take with it. Both actors hold `TENANT_ADMIN`,
 * every chart code included, so no refusal here can be explained by a missing permission.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ChartOfAccountsSeparationOfDutiesIntegrationTests(
    private val lifecycle: GlAccountLifecycleService,
    private val chart: ChartOfAccountsService,
    private val accounts: GlAccountStore,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `edit-by-B, submit-by-A, approve-by-B cannot happen, as the draft is its author's alone`() {
        // COA-03: an earlier revision let any gl_account.update holder rewrite another actor's
        // draft, so B could edit A's account, A submit it unread, and B approve content B wrote.
        val organisationId = organisation("author")
        val other = checker()
        val account = draft(organisationId, "1010")

        val edit =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    chart.update(
                        UpdateGlAccountCommand(
                            organisationId = organisationId,
                            actorId = other,
                            accountId = account.id,
                            name = "Rewritten by the checker",
                        ),
                    )
                }
            }
        assertEquals(NOT_THE_MAKER, edit.code)
        val submit =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { lifecycle.submit(command(organisationId, account.id, other)) }
            }
        assertEquals(NOT_THE_MAKER, submit.code)
        assertEquals("Account 1010", accounts.findById(organisationId, account.id)?.name)
        assertEquals(GlAccountStatus.DRAFT, accounts.findById(organisationId, account.id)?.status)

        // The positive control: the author writes and submits, the other actor approves.
        withRequestContext { lifecycle.submit(command(organisationId, account.id, MAKER)) }
        val approved =
            withRequestContext { lifecycle.approve(command(organisationId, account.id, other)) }
        assertEquals(GlAccountStatus.ACTIVE, approved.status)
    }

    @Test
    fun `the author of an account cannot approve it even when another actor submitted it`() {
        // The latest-submitter rule alone let the creator approve whenever someone else's SUBMIT
        // row was the latest. Author-only submission prevents that for new submissions; a legacy
        // row (here: the author rewritten after MAKER submitted) must still be refused.
        val organisationId = organisation("creator")
        val other = checker()
        val account = draft(organisationId, "1010")
        withRequestContext { lifecycle.submit(command(organisationId, account.id, MAKER)) }
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.CREATED_BY, other)
            .where(GL_ACCOUNT.ID.eq(account.id))
            .execute()

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { lifecycle.approve(command(organisationId, account.id, other)) }
            }

        assertEquals(SELF_APPROVAL, failure.code)
        assertEquals(
            GlAccountStatus.PENDING_APPROVAL,
            accounts.findById(organisationId, account.id)?.status,
        )
    }

    @Test
    fun `an approval with no recorded submission is refused, and the refusal is audited`() {
        val organisationId = organisation("no-submit")
        val account = draft(organisationId, "1010")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, GlAccountStatus.PENDING_APPROVAL.name)
            .where(GL_ACCOUNT.ID.eq(account.id))
            .execute()

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    lifecycle.approve(command(organisationId, account.id, checker()))
                }
            }

        assertEquals(SELF_APPROVAL, failure.code)
        assertEquals(1, denied(organisationId, "gl_account.approve", SELF_APPROVAL))
    }

    @Test
    fun `a refused self-approval leaves a DENIED row that survives the rollback`() {
        // COA-11: a refused self-approval used to leave nothing at all, so the attempt was
        // invisible to the detective control that exists to see it.
        val organisationId = organisation("self-denied")
        val account = draft(organisationId, "1010")
        withRequestContext { lifecycle.submit(command(organisationId, account.id, MAKER)) }

        assertFailsWith<ForbiddenOperationException> {
            withRequestContext { lifecycle.approve(command(organisationId, account.id, MAKER)) }
        }

        assertEquals(1, denied(organisationId, "gl_account.approve", SELF_APPROVAL))
        val row =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
                .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                .fetchSingle()
        assertEquals(MAKER, row.actorUserId)
        assertEquals("USER", row.actorType)
        assertEquals(account.id, row.entityId)
        AccountingAuditScan.assertCarriesNoFreeText(dsl, organisationId, "Because")
    }

    @Test
    fun `the system actor neither approves nor deactivates an account`() {
        // COA-05, inverted: the ordinary permission check authorises the sentinel before it reads
        // any grant, so a batch path could approve a person's submission with nobody holding
        // gl_account.approve, and the different-actor rule was met trivially against a human.
        val organisationId = organisation("sentinel")
        val account = draft(organisationId, "1010")
        withRequestContext { lifecycle.submit(command(organisationId, account.id, MAKER)) }

        val approve =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    lifecycle.approve(command(organisationId, account.id, SystemActor.ID))
                }
            }
        assertEquals(SYSTEM_ACTOR_REFUSED, approve.code)
        assertEquals(
            GlAccountStatus.PENDING_APPROVAL,
            accounts.findById(organisationId, account.id)?.status,
        )

        withRequestContext { lifecycle.approve(command(organisationId, account.id, checker())) }
        val deactivate =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    lifecycle.deactivate(command(organisationId, account.id, SystemActor.ID))
                }
            }
        assertEquals(SYSTEM_ACTOR_REFUSED, deactivate.code)
        assertEquals(GlAccountStatus.ACTIVE, accounts.findById(organisationId, account.id)?.status)
        assertEquals(
            2,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(organisationId)
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                    .and(AUDIT_EVENT.ACTOR_TYPE.eq("SYSTEM")),
            ),
            "both refused sentinel attempts are recorded, attributed to the system",
        )
    }

    @Test
    fun `a command naming another actor than the request is refused before anything is read`() {
        // SEC-06: the actor and organisation are command fields, so a caller could name someone
        // else's identity (the maker as the checker, a sentinel as either). The services now
        // reconcile them with the ambient request first, as the posting engine always did.
        val organisationId = organisation("context")
        val account = draft(organisationId, "1010")
        withRequestContext { lifecycle.submit(command(organisationId, account.id, MAKER)) }

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                asRequest(organisationId, MAKER) {
                    lifecycle.approve(command(organisationId, account.id, checker()))
                }
            }

        assertEquals("accounting.context_mismatch", failure.code)
        assertEquals(
            GlAccountStatus.PENDING_APPROVAL,
            accounts.findById(organisationId, account.id)?.status,
        )
        // The same command under its own actor's request is approved.
        val approved =
            asRequest(organisationId, checker()) {
                lifecycle.approve(command(organisationId, account.id, checker()))
            }
        assertEquals(GlAccountStatus.ACTIVE, approved.status)
    }

    private fun <T> asRequest(
        organisationId: UUID,
        actorId: UUID,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(organisationId),
                actor = ActorContext(actorId, null, null, null),
            ),
        ) { withRequestContext(block) }

    private fun denied(
        organisationId: UUID,
        action: String,
        refusalCode: String,
    ): Int =
        dsl
            .selectFrom(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .fetch()
            .count { it.metadataJsonb?.data()?.contains("\"$refusalCode\"") == true }

    private fun organisation(label: String): UUID {
        val organisationId = tenants.createActiveOrganisation("coa-sod-$label", MAKER)
        tenants.grantTenantAdmin(organisationId, checker())
        return organisationId
    }

    private fun draft(
        organisationId: UUID,
        code: String,
    ): GlAccount =
        withRequestContext {
            chart.create(
                CreateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = MAKER,
                    code = AccountCode(code),
                    name = "Account $code",
                    accountClass = AccountClass.ASSET,
                    usage = AccountUsage.POSTABLE,
                ),
            )
        }

    private fun command(
        organisationId: UUID,
        accountId: UUID,
        actorId: UUID,
        reason: String? = "Because",
    ) = GlAccountTransitionCommand(
        organisationId = organisationId,
        accountId = accountId,
        actorId = actorId,
        reason = reason,
    )

    /** A checker owned by this suite, so no seeded actor accumulates roles another test counts. */
    private fun checker(): UUID {
        val existing =
            dsl
                .select(USER_ACCOUNT.ID)
                .from(USER_ACCOUNT)
                .where(USER_ACCOUNT.USERNAME.eq(CHECKER_USERNAME))
                .fetchOne(USER_ACCOUNT.ID)
        if (existing != null) {
            return existing
        }
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.USERNAME, CHECKER_USERNAME)
            .set(USER_ACCOUNT.EMAIL, "$CHECKER_USERNAME@finaxis.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Chart Separation Checker")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .returning(USER_ACCOUNT.ID)
            .fetchOne()!!
            .id!!
    }

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        const val CHECKER_USERNAME = "coa.sod.checker"
        const val NOT_THE_MAKER = "accounting.gl_account_not_the_maker"
        const val SELF_APPROVAL = "accounting.gl_account_self_approval"
        const val SYSTEM_ACTOR_REFUSED = "accounting.system_actor_refused"
    }
}
