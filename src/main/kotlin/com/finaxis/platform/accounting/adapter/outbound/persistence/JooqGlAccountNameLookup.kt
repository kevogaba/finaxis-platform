package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.GlAccountNameLookup
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads account codes and names from `gl_account` in one tenant-filtered statement. */
@Component
class JooqGlAccountNameLookup(
    private val dsl: DSLContext,
) : GlAccountNameLookup {
    override fun find(
        organisationId: UUID,
        accountIds: Collection<UUID>,
    ): Map<UUID, GlAccountName> {
        if (accountIds.isEmpty()) {
            return emptyMap()
        }
        return dsl
            .select(GL_ACCOUNT.ID, GL_ACCOUNT.ACCOUNT_CODE, GL_ACCOUNT.ACCOUNT_NAME)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT.ID.`in`(accountIds.toSet()))
            .fetch()
            .associate { row ->
                row.value1().requireValue() to
                    GlAccountName(row.value2().requireValue(), row.value3().requireValue())
            }
    }
}
