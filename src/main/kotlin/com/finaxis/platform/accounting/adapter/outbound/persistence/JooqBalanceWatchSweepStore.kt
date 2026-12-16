package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.watch.BalanceWatchSweepStore
import com.finaxis.platform.accounting.application.watch.WatchedAccount
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.BalanceWatchThresholdStatus
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.jooq.tables.references.BALANCE_WATCH_THRESHOLD
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import org.jooq.Condition
import org.jooq.DSLContext
import org.springframework.stereotype.Component

/**
 * The accounts the balance-watch step considers (#449), read across tenants in one statement:
 * every `ACTIVE` or `INACTIVE` account carrying a tag, joined to the tenant's approved threshold
 * for that tag's kind (`uq_balance_watch_threshold_approved`) and its business date, so a tenant
 * with no approved threshold, or no business date, contributes nothing. Permission-free by design;
 * only the sweep may use it.
 */
@Component
class JooqBalanceWatchSweepStore(
    private val dsl: DSLContext,
) : BalanceWatchSweepStore {
    override fun countWatchedAccounts(): Int =
        dsl
            .selectCount()
            .from(GL_ACCOUNT)
            .join(BALANCE_WATCH_THRESHOLD)
            .on(thresholdMatchesAccount())
            .join(BUSINESS_DATE)
            .on(BUSINESS_DATE.ORGANISATION_ID.eq(GL_ACCOUNT.ORGANISATION_ID))
            .where(isWatched())
            .fetchSingle()
            .value1() ?: 0

    override fun watchedAccounts(
        limit: Int,
        offset: Int,
    ): List<WatchedAccount> =
        dsl
            .select(
                GL_ACCOUNT.ORGANISATION_ID,
                GL_ACCOUNT.ID,
                GL_ACCOUNT.BALANCE_WATCH,
                BALANCE_WATCH_THRESHOLD.THRESHOLD_AMOUNT,
                BUSINESS_DATE.CURRENT_BUSINESS_DATE,
            ).from(GL_ACCOUNT)
            .join(BALANCE_WATCH_THRESHOLD)
            .on(thresholdMatchesAccount())
            .join(BUSINESS_DATE)
            .on(BUSINESS_DATE.ORGANISATION_ID.eq(GL_ACCOUNT.ORGANISATION_ID))
            .where(isWatched())
            .orderBy(GL_ACCOUNT.ORGANISATION_ID, GL_ACCOUNT.ID)
            .limit(limit)
            .offset(offset)
            .fetch { row ->
                WatchedAccount(
                    organisationId = checkNotNull(row[GL_ACCOUNT.ORGANISATION_ID]),
                    accountId = checkNotNull(row[GL_ACCOUNT.ID]),
                    watchKind =
                        BalanceWatchKind.valueOf(
                            checkNotNull(row[GL_ACCOUNT.BALANCE_WATCH]),
                        ),
                    thresholdAmount =
                        checkNotNull(
                            row[BALANCE_WATCH_THRESHOLD.THRESHOLD_AMOUNT],
                        ),
                    businessDate = checkNotNull(row[BUSINESS_DATE.CURRENT_BUSINESS_DATE]),
                )
            }

    private fun thresholdMatchesAccount(): Condition =
        BALANCE_WATCH_THRESHOLD.ORGANISATION_ID
            .eq(GL_ACCOUNT.ORGANISATION_ID)
            .and(BALANCE_WATCH_THRESHOLD.WATCH_KIND.eq(GL_ACCOUNT.BALANCE_WATCH))
            .and(BALANCE_WATCH_THRESHOLD.STATUS.eq(BalanceWatchThresholdStatus.APPROVED.name))

    private fun isWatched(): Condition =
        GL_ACCOUNT.BALANCE_WATCH
            .isNotNull
            .and(
                GL_ACCOUNT.STATUS.`in`(
                    GlAccountStatus.ACTIVE.name,
                    GlAccountStatus.INACTIVE.name,
                ),
            )
}
