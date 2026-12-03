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
 * Ordered by `(organisation_id, control_subledger_kind)`, the key of the partial index
 * `idx_gl_account_control`, which also identifies a control account (`uq_gl_account_control_kind`),
 * so a window is an index range and the order is total. The one deliberately cross-tenant read in
 * accounting: it returns identifiers and a class, and each proof it leads to is tenant-scoped.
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
            .orderBy(GL_ACCOUNT.ORGANISATION_ID, GL_ACCOUNT.CONTROL_SUBLEDGER_KIND)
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
