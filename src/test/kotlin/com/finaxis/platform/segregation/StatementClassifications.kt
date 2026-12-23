package com.finaxis.platform.segregation

import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.REPORTING_LINE
import org.jooq.DSLContext
import java.util.UUID

/**
 * Classifies every seeded account of [organisationId] that a cash-flow or equity-component line
 * applies to, on a seeded line of [packId] (#526): an unclassified one makes both statements
 * refuse, and the probes of those routes would then prove nothing. Run after every account is
 * planted.
 */
fun classifyForStatements(
    dsl: DSLContext,
    organisationId: UUID,
    packId: UUID,
) {
    listOf(
        ClassificationScheme.CASH_FLOW to "OTHER_ASSETS",
        ClassificationScheme.EQUITY_COMPONENT to "OTHER_RESERVES",
    ).forEach { (scheme, lineCode) ->
        val lineId =
            checkNotNull(
                dsl
                    .select(REPORTING_LINE.ID)
                    .from(REPORTING_LINE)
                    .where(REPORTING_LINE.PACK_ID.eq(packId))
                    .and(REPORTING_LINE.SCHEME.eq(scheme.name))
                    .and(REPORTING_LINE.LINE_CODE.eq(lineCode))
                    .fetchOne(REPORTING_LINE.ID),
            )
        dsl
            .select(GL_ACCOUNT.ID)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT.ACCOUNT_USAGE.eq("POSTABLE"))
            .and(GL_ACCOUNT.STATUS.`in`("ACTIVE", "INACTIVE"))
            .and(
                GL_ACCOUNT.ACCOUNT_CLASS.`in`(
                    AccountClass.entries.filter(scheme::appliesTo).map { it.name },
                ),
            ).fetch(GL_ACCOUNT.ID)
            .forEach { accountId ->
                ReportingLineFixture.classification(
                    dsl,
                    organisationId,
                    checkNotNull(accountId),
                    lineId,
                    scheme.name to scheme.name,
                )
            }
    }
}
