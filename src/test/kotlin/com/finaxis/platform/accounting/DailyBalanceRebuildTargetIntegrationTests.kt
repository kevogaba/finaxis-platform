package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.TestMemberNumbers
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.balances.RebuildDailyBalancesCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.foundation.ViewCoupledGrants
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE_REBUILD
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What an operator rebuild of the daily-balance projection does with an account or branch that is
 * not the tenant's.
 *
 * The rebuild's evidence row (`gl_account_daily_balance_rebuild`, `V43`) has tenant-safe foreign
 * keys to both, so without a check of its own such a rebuild ended in a foreign-key violation: a
 * 500 with no stable code, which also rolled back the audit row. These pin the named refusal that
 * replaced it: raised before the tenant's build lock, leaving no evidence row and no audit row (a
 * malformed target, not a missing control), and identical for another tenant's id and an unknown
 * one, so a refusal never reveals that an id exists elsewhere.
 *
 * Split from `DailyBalanceOperatorIntegrationTests`, which proves the rebuild's repair, its reason
 * and its evidence, to keep each class a readable size.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DailyBalanceRebuildTargetIntegrationTests(
    private val dsl: DSLContext,
    private val projection: DailyBalanceProjectionService,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a rebuild of an unknown account is refused as not found`() {
        val tenant = fixture.createTenant("rebuild-target-unknown-account")
        val actor = operatorOf(tenant, "unknown-acct")

        val unknown = assertTargetRefused<ResourceNotFoundException>(tenant, actor, uuidV7(), null)

        assertEquals(PostingErrorCodes.GL_ACCOUNT_NOT_FOUND, unknown.first)
    }

    @Test
    fun `a rebuild of another tenant's account is refused exactly as an unknown one`() {
        val tenant = fixture.createTenant("rebuild-target-foreign-account")
        val other = fixture.createTenant("rebuild-target-foreign-account-owner")
        val actor = operatorOf(tenant, "foreign-acct")

        val foreign =
            assertTargetRefused<ResourceNotFoundException>(
                tenant,
                actor,
                other.debitAccountId,
                null,
            )
        val unknown = assertTargetRefused<ResourceNotFoundException>(tenant, actor, uuidV7(), null)

        assertEquals(PostingErrorCodes.GL_ACCOUNT_NOT_FOUND, foreign.first)
        assertEquals(unknown, foreign, "another tenant's account reads exactly as an unknown one")
    }

    @Test
    fun `a rebuild of an unknown branch is refused as not in the organisation`() {
        val tenant = fixture.createTenant("rebuild-target-unknown-branch")
        val actor = operatorOf(tenant, "unknown-brn")

        val unknown =
            assertTargetRefused<InvalidOperationException>(
                tenant,
                actor,
                tenant.debitAccountId,
                uuidV7(),
            )

        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, unknown.first)
    }

    @Test
    fun `a rebuild of another tenant's branch is refused exactly as an unknown one`() {
        val tenant = fixture.createTenant("rebuild-target-foreign-branch")
        val other = fixture.createTenant("rebuild-target-foreign-branch-owner")
        val actor = operatorOf(tenant, "foreign-brn")

        val foreign =
            assertTargetRefused<InvalidOperationException>(
                tenant,
                actor,
                tenant.debitAccountId,
                other.branchId,
            )
        val unknown =
            assertTargetRefused<InvalidOperationException>(
                tenant,
                actor,
                tenant.debitAccountId,
                uuidV7(),
            )

        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, foreign.first)
        assertEquals(unknown, foreign, "another tenant's branch reads exactly as an unknown one")
    }

    @Test
    fun `a rebuild of a known account succeeds with its branch and with no branch`() {
        val tenant = fixture.createTenant("rebuild-target-known")
        val actor = operatorOf(tenant, "known")
        postJournal(tenant, "100.000000")
        projection.settleDay(tenant.organisationId, DAY)

        val branchScoped =
            projection.rebuild(
                rebuildOf(tenant, actor, tenant.debitAccountId, tenant.branchId, "branch repair"),
            )
        val accountWide =
            projection.rebuild(
                rebuildOf(tenant, actor, tenant.debitAccountId, null, "account-wide repair"),
            )

        assertEquals(1, branchScoped, "the branch's one series was rebuilt")
        assertEquals(1, accountWide, "a branch-less rebuild is still allowed")
        assertEquals(
            setOf(tenant.branchId, null),
            dsl
                .select(GL_ACCOUNT_DAILY_BALANCE_REBUILD.BRANCH_ID)
                .from(GL_ACCOUNT_DAILY_BALANCE_REBUILD)
                .where(GL_ACCOUNT_DAILY_BALANCE_REBUILD.ORGANISATION_ID.eq(tenant.organisationId))
                .fetch(GL_ACCOUNT_DAILY_BALANCE_REBUILD.BRANCH_ID)
                .toSet(),
            "both accepted rebuilds left their evidence",
        )
    }

    /**
     * Rebuilds [accountId] (and [branchId]) for [tenant], expecting the named refusal [T], and
     * proves it left no evidence row and no audit row of either outcome. Returns the code and safe
     * detail, so a caller can compare an unknown target's refusal with a foreign one's.
     */
    private inline fun <reified T : ApplicationException> assertTargetRefused(
        tenant: JournalSchemaFixture.Tenant,
        actor: UUID,
        accountId: UUID,
        branchId: UUID?,
    ): Pair<String, String> {
        val failure =
            assertFailsWith<T> {
                projection.rebuild(rebuildOf(tenant, actor, accountId, branchId, "stray id"))
            }
        assertEquals(
            0,
            dsl.fetchCount(
                GL_ACCOUNT_DAILY_BALANCE_REBUILD,
                GL_ACCOUNT_DAILY_BALANCE_REBUILD.ORGANISATION_ID.eq(tenant.organisationId),
            ),
            "a refused target leaves no evidence of a rebuild",
        )
        assertEquals(
            0,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(tenant.organisationId)
                    .and(AUDIT_EVENT.ACTION.eq(AccountingAuditActions.DAILY_BALANCE_REBUILD)),
            ),
            "a malformed target is refused, not audited",
        )
        return failure.code to failure.safeDetail
    }

    private fun rebuildOf(
        tenant: JournalSchemaFixture.Tenant,
        actorId: UUID,
        accountId: UUID,
        branchId: UUID?,
        reason: String,
    ) = RebuildDailyBalancesCommand(
        organisationId = tenant.organisationId,
        accountId = accountId,
        branchId = branchId,
        fromDate = DAY,
        actorId = actorId,
        reason = reason,
    )

    /** An active member of [tenant] holding `reconciliation.run` and the views it implies. */
    private fun operatorOf(
        tenant: JournalSchemaFixture.Tenant,
        label: String,
    ): UUID {
        val now = OffsetDateTime.now()
        val suffix = "$label.${UUID.randomUUID()}"
        val userId =
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.USERNAME, "rebuild.$suffix")
                .set(USER_ACCOUNT.EMAIL, "rebuild.$suffix@finaxis.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, "Rebuild $label")
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .returning(USER_ACCOUNT.ID)
                .fetchOne()!!
                .id!!
        dsl
            .insertInto(USER_ORGANISATION_MEMBERSHIP)
            .set(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID, tenant.organisationId)
            .set(USER_ORGANISATION_MEMBERSHIP.USER_ID, userId)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS, "ACTIVE")
            .set(
                USER_ORGANISATION_MEMBERSHIP.MEMBER_NUMBER,
                TestMemberNumbers.next(dsl, tenant.organisationId),
            ).set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_TYPE, "STAFF")
            .set(USER_ORGANISATION_MEMBERSHIP.JOINED_AT, now)
            .set(USER_ORGANISATION_MEMBERSHIP.CREATED_AT, now)
            .set(USER_ORGANISATION_MEMBERSHIP.UPDATED_AT, now)
            .execute()
        ViewCoupledGrants.grantDirectly(
            dsl,
            tenant.organisationId,
            userId,
            AccountingPermissions.RECONCILIATION_RUN,
        )
        return userId
    }

    /** One balanced journal on [DAY] in the tenant's branch, debiting its debit account. */
    private fun postJournal(
        tenant: JournalSchemaFixture.Tenant,
        amount: String,
    ) {
        val money = BigDecimal(amount)
        fixture.inTransaction { journal ->
            val journalId =
                journal.insertJournalEntry(
                    tenant,
                    totalDebit = money,
                    totalCredit = money,
                    branchId = tenant.branchId,
                    businessDate = DAY,
                    postingDate = DAY,
                )
            listOf(tenant.debitAccountId to "DEBIT", tenant.creditAccountId to "CREDIT")
                .forEachIndexed { index, (accountId, direction) ->
                    journal.insertJournalLine(
                        tenant,
                        journalId,
                        lineNumber = index + 1,
                        glAccountId = accountId,
                        direction = direction,
                        amount = money,
                        postingDate = DAY,
                        branchId = tenant.branchId,
                    )
                }
        }
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2026, 8, 10)
    }
}
