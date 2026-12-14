package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.balances.DailyBalanceRebuild
import com.finaxis.platform.accounting.application.balances.DailyBalanceRebuildLog
import com.finaxis.platform.jooq.tables.records.GlAccountDailyBalanceRebuildRecord
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE_REBUILD
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.ZoneOffset
import java.util.UUID

/**
 * The `gl_account_daily_balance_rebuild` adapter (#387): one insert per accepted rebuild, and the
 * bounded, newest-first read `idx_gl_account_daily_balance_rebuild_account` serves. Every statement
 * carries the tenant. Nothing here updates or deletes, and `V43` grants the application neither.
 */
@Component
class JooqDailyBalanceRebuildLog(
    private val dsl: DSLContext,
) : DailyBalanceRebuildLog {
    override fun record(rebuild: DailyBalanceRebuild) {
        // The evidence belongs to the rebuild's transaction: written on an autocommit connection,
        // it would survive the rebuild it records rolling back.
        requireActiveTransaction("Recording a daily-balance rebuild")
        dsl
            .insertInto(GL_ACCOUNT_DAILY_BALANCE_REBUILD)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.ORGANISATION_ID, rebuild.organisationId)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.GL_ACCOUNT_ID, rebuild.accountId)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.BRANCH_ID, rebuild.branchId)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.FROM_DATE, rebuild.fromDate)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.REASON, rebuild.reason)
            .set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.SERIES_REBUILT, rebuild.seriesRebuilt)
            .set(
                GL_ACCOUNT_DAILY_BALANCE_REBUILD.BUILT_FOR_BUSINESS_DATE,
                rebuild.builtForBusinessDate,
            ).set(
                GL_ACCOUNT_DAILY_BALANCE_REBUILD.CREATED_AT,
                rebuild.rebuiltAt.atOffset(ZoneOffset.UTC),
            ).set(GL_ACCOUNT_DAILY_BALANCE_REBUILD.CREATED_BY, rebuild.actorId)
            .execute()
    }

    override fun list(
        organisationId: UUID,
        accountId: UUID,
        offset: Long,
        limit: Int,
    ): List<DailyBalanceRebuild> =
        dsl
            .selectFrom(GL_ACCOUNT_DAILY_BALANCE_REBUILD)
            .where(GL_ACCOUNT_DAILY_BALANCE_REBUILD.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT_DAILY_BALANCE_REBUILD.GL_ACCOUNT_ID.eq(accountId))
            .orderBy(
                GL_ACCOUNT_DAILY_BALANCE_REBUILD.CREATED_AT.desc(),
                GL_ACCOUNT_DAILY_BALANCE_REBUILD.ID.desc(),
            ).limit(limit)
            .offset(offset)
            .fetch(::toRebuild)

    override fun count(
        organisationId: UUID,
        accountId: UUID,
    ): Long =
        dsl
            .fetchCount(
                GL_ACCOUNT_DAILY_BALANCE_REBUILD,
                GL_ACCOUNT_DAILY_BALANCE_REBUILD.ORGANISATION_ID
                    .eq(organisationId)
                    .and(GL_ACCOUNT_DAILY_BALANCE_REBUILD.GL_ACCOUNT_ID.eq(accountId)),
            ).toLong()

    private fun toRebuild(record: GlAccountDailyBalanceRebuildRecord) =
        DailyBalanceRebuild(
            organisationId = record.organisationId.requireValue(),
            accountId = record.glAccountId.requireValue(),
            branchId = record.branchId,
            fromDate = record.fromDate.requireValue(),
            reason = record.reason.requireValue(),
            seriesRebuilt = record.seriesRebuilt.requireValue(),
            builtForBusinessDate = record.builtForBusinessDate.requireValue(),
            actorId = record.createdBy.requireValue(),
            rebuiltAt = record.createdAt.requireValue().toInstant(),
        )
}
