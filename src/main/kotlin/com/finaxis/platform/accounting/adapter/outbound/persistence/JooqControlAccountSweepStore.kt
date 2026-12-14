package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountSweepStore
import com.finaxis.platform.accounting.application.reconciliation.ForeignSweepCandidate
import com.finaxis.platform.accounting.application.reconciliation.SweepCandidate
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The control accounts of every tenant, for the scheduled proof sweep.
 *
 * Ordered by the account's `id`, a UUIDv7 and so the order accounts were created in (#392). The
 * sweep's window is an offset into this order, so the order must not move an account that is
 * already in it: under `(organisation_id, control_subledger_kind)`, the order this used to take, a
 * control account added to any tenant that sorts earlier shifted every later account one place
 * back, and the account at a window's edge slipped into the window already proven that rotation and
 * was skipped until the next. A new account takes a new, later id, so it joins at the end and no
 * existing account's position changes. The order is total (`id` is the key). The control accounts
 * are few (at most one per class per tenant, `uq_gl_account_control_kind`), so the sort is cheap.
 * The one deliberately cross-tenant read in accounting: it returns identifiers and a class, and
 * each proof it leads to is tenant-scoped.
 *
 * The foreign-currency accounts (#443) are enumerated the same way and in the same order: the
 * accounts that can hold lines (`ACTIVE`, `INACTIVE`) whose currency is not their organisation's
 * functional currency. The functional currency is read through [AccountingTenantLookup], never
 * from lifecycle's tables: the distinct (organisation, currency) pairs of live accounts are read
 * first (a handful per tenant, never a row per account), the port is asked once per organisation,
 * and the accounts are then selected by the pairs that differ. A new account takes a later id and
 * joins the end of the order.
 */
@Component
class JooqControlAccountSweepStore(
    private val dsl: DSLContext,
    private val tenants: AccountingTenantLookup,
) : ControlAccountSweepStore {
    override fun countControlAccounts(): Int =
        dsl.fetchCount(GL_ACCOUNT, GL_ACCOUNT.IS_CONTROL_ACCOUNT.isTrue)

    override fun controlAccounts(
        limit: Int,
        offset: Int,
    ): List<SweepCandidate> =
        dsl
            .select(GL_ACCOUNT.ORGANISATION_ID, GL_ACCOUNT.ID, GL_ACCOUNT.CONTROL_SUBLEDGER_KIND)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.IS_CONTROL_ACCOUNT.isTrue)
            .orderBy(GL_ACCOUNT.ID)
            .limit(limit)
            .offset(offset)
            .fetch { record ->
                SweepCandidate(
                    organisationId = requireNotNull(record[GL_ACCOUNT.ORGANISATION_ID]),
                    accountId = requireNotNull(record[GL_ACCOUNT.ID]),
                    kind =
                        ControlSubledgerKind.valueOf(
                            requireNotNull(record[GL_ACCOUNT.CONTROL_SUBLEDGER_KIND]),
                        ),
                )
            }

    override fun countForeignAccounts(): Int =
        foreignPairs()?.let { pairs ->
            dsl
                .selectCount()
                .from(GL_ACCOUNT)
                .where(isForeign(pairs))
                .fetchOne(0, Int::class.java)
        } ?: 0

    override fun foreignAccounts(
        limit: Int,
        offset: Int,
    ): List<ForeignSweepCandidate> =
        foreignPairs()
            ?.let { pairs ->
                dsl
                    .select(GL_ACCOUNT.ORGANISATION_ID, GL_ACCOUNT.ID)
                    .from(GL_ACCOUNT)
                    .where(isForeign(pairs))
                    .orderBy(GL_ACCOUNT.ID)
                    .limit(limit)
                    .offset(offset)
                    .fetch { record ->
                        ForeignSweepCandidate(
                            organisationId = requireNotNull(record[GL_ACCOUNT.ORGANISATION_ID]),
                            accountId = requireNotNull(record[GL_ACCOUNT.ID]),
                        )
                    }
            }.orEmpty()

    /**
     * The (organisation, currency) pairs of live accounts whose currency is not the tenant's
     * functional one, or null when there are none. One port call per organisation.
     */
    private fun foreignPairs(): List<Pair<UUID, String>>? {
        val functional = mutableMapOf<UUID, String?>()
        return dsl
            .selectDistinct(GL_ACCOUNT.ORGANISATION_ID, GL_ACCOUNT.CURRENCY_CODE)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.STATUS.`in`(LIVE_STATUSES))
            .fetch {
                it[GL_ACCOUNT.ORGANISATION_ID].requireValue() to
                    it[GL_ACCOUNT.CURRENCY_CODE].requireValue().trim()
            }.filter { (organisationId, currency) ->
                val own =
                    functional.getOrPut(
                        organisationId,
                    ) { tenants.functionalCurrencyOf(organisationId) }
                own != null && own != currency
            }.ifEmpty { null }
    }

    private fun isForeign(pairs: List<Pair<UUID, String>>): Condition =
        GL_ACCOUNT.STATUS.`in`(LIVE_STATUSES).and(
            DSL
                .row(GL_ACCOUNT.ORGANISATION_ID, GL_ACCOUNT.CURRENCY_CODE)
                .`in`(
                    pairs.map { (organisationId, currency) ->
                        DSL.row(organisationId, currency)
                    },
                ),
        )

    private companion object {
        val LIVE_STATUSES = listOf("ACTIVE", "INACTIVE")
    }
}
