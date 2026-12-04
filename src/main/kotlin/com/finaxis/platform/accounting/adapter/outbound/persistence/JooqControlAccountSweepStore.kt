package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountSweepStore
import com.finaxis.platform.accounting.application.reconciliation.SweepCandidate
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import org.jooq.DSLContext
import org.springframework.stereotype.Component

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
 */
@Component
class JooqControlAccountSweepStore(
    private val dsl: DSLContext,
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
}
