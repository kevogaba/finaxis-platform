package com.finaxis.platform.lifecycle.adapter.outbound.member

import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.member.MemberTenantDirectory
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/** The `ACTIVE` tenants, the platform organisation excepted. */
@Component
class JooqMemberTenantDirectory(
    private val dsl: DSLContext,
) : MemberTenantDirectory {
    override fun activeOrganisationIds(): List<UUID> =
        dsl
            .select(ORGANISATION.ID)
            .from(ORGANISATION)
            .where(ORGANISATION.STATUS.eq(OrganisationLifecycleState.ACTIVE.name))
            .and(ORGANISATION.ID.ne(PlatformOrganisation.ID))
            .orderBy(ORGANISATION.ID)
            .fetch { checkNotNull(it.value1()) }
}
