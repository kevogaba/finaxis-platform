package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.classification.GlAccountClassificationStore
import com.finaxis.platform.accounting.application.classification.IncompleteAccount
import com.finaxis.platform.accounting.application.classification.IncompleteAccountsQuery
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountClassification
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.ClassificationChanges
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_CLASSIFICATION
import com.finaxis.platform.jooq.tables.references.REPORTING_LINE
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Select
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import com.finaxis.platform.jooq.tables.ReportingLine as ReportingLineTable

/**
 * The `gl_account_classification` adapter (`V72`, #521): the tenant predicate on every statement,
 * and writes of only the rows a replacement changes. The caller holds the account's row lock.
 */
@Component
class JooqGlAccountClassificationStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : GlAccountClassificationStore {
    override fun of(
        organisationId: UUID,
        accountId: UUID,
    ): List<AccountClassification> =
        dsl
            .selectFrom(GL_ACCOUNT_CLASSIFICATION)
            .where(GL_ACCOUNT_CLASSIFICATION.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT_CLASSIFICATION.GL_ACCOUNT_ID.eq(accountId))
            .orderBy(
                GL_ACCOUNT_CLASSIFICATION.SCHEME,
                GL_ACCOUNT_CLASSIFICATION.STATEMENT_CODE,
            ).fetch()
            .map {
                AccountClassification(
                    scheme = ClassificationScheme.valueOf(it.scheme.requireValue()),
                    statementCode = it.statementCode.requireValue(),
                    reportingLineId = it.reportingLineId.requireValue(),
                )
            }

    override fun replace(
        organisationId: UUID,
        accountId: UUID,
        changes: ClassificationChanges,
        actorId: UUID,
    ) {
        requireActiveTransaction("Replacing the classifications of an account")
        val now = OffsetDateTime.now(clock)
        changes.deleted.forEach { item ->
            dsl
                .deleteFrom(GL_ACCOUNT_CLASSIFICATION)
                .where(keyOf(organisationId, accountId, item))
                .execute()
        }
        changes.modified.forEach { (_, item) ->
            dsl
                .update(GL_ACCOUNT_CLASSIFICATION)
                .set(GL_ACCOUNT_CLASSIFICATION.REPORTING_LINE_ID, item.reportingLineId)
                .set(GL_ACCOUNT_CLASSIFICATION.UPDATED_AT, now)
                .set(GL_ACCOUNT_CLASSIFICATION.UPDATED_BY, actorId)
                .set(
                    GL_ACCOUNT_CLASSIFICATION.ROW_VERSION,
                    GL_ACCOUNT_CLASSIFICATION.ROW_VERSION.plus(1),
                ).where(keyOf(organisationId, accountId, item))
                .execute()
        }
        changes.added.forEach { item ->
            dsl
                .insertInto(GL_ACCOUNT_CLASSIFICATION)
                .set(GL_ACCOUNT_CLASSIFICATION.ORGANISATION_ID, organisationId)
                .set(GL_ACCOUNT_CLASSIFICATION.GL_ACCOUNT_ID, accountId)
                .set(GL_ACCOUNT_CLASSIFICATION.SCHEME, item.scheme.name)
                .set(GL_ACCOUNT_CLASSIFICATION.STATEMENT_CODE, item.statementCode)
                .set(GL_ACCOUNT_CLASSIFICATION.REPORTING_LINE_ID, item.reportingLineId)
                .set(GL_ACCOUNT_CLASSIFICATION.CREATED_AT, now)
                .set(GL_ACCOUNT_CLASSIFICATION.CREATED_BY, actorId)
                .set(GL_ACCOUNT_CLASSIFICATION.UPDATED_AT, now)
                .set(GL_ACCOUNT_CLASSIFICATION.UPDATED_BY, actorId)
                .execute()
        }
    }

    override fun linesByAccount(
        organisationId: UUID,
        packId: UUID,
        asOf: LocalDate,
        scheme: ClassificationScheme,
    ): Map<UUID, UUID> {
        val named = REPORTING_LINE.`as`("named")
        return dsl
            .select(GL_ACCOUNT_CLASSIFICATION.GL_ACCOUNT_ID, REPORTING_LINE.ID)
            .from(GL_ACCOUNT_CLASSIFICATION)
            .join(named)
            .on(named.ID.eq(GL_ACCOUNT_CLASSIFICATION.REPORTING_LINE_ID))
            .join(REPORTING_LINE)
            .on(sameCode(named))
            .where(GL_ACCOUNT_CLASSIFICATION.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT_CLASSIFICATION.SCHEME.eq(scheme.name))
            .and(inForceOf(packId, asOf))
            .fetch()
            .associate { it.value1().requireValue() to it.value2().requireValue() }
    }

    override fun listIncomplete(
        query: IncompleteAccountsQuery,
        offset: Long,
        limit: Int,
    ): List<IncompleteAccount> {
        val missing = missingColumns(query)
        if (missing.isEmpty()) return emptyList()
        val flags: List<Field<Boolean>> =
            missing.map { (scheme, condition) -> DSL.field(condition).`as`(scheme.name) }
        return dsl
            .select(
                GL_ACCOUNT.ID,
                GL_ACCOUNT.ACCOUNT_CODE,
                GL_ACCOUNT.ACCOUNT_NAME,
                GL_ACCOUNT.ACCOUNT_CLASS,
                GL_ACCOUNT.STATUS,
            ).select(flags)
            .from(GL_ACCOUNT)
            .where(live(query.organisationId))
            .and(DSL.or(missing.values))
            .orderBy(GL_ACCOUNT.ACCOUNT_CODE, GL_ACCOUNT.ID)
            .limit(limit)
            .offset(offset)
            .fetch()
            .map { record ->
                IncompleteAccount(
                    accountId = record.get(GL_ACCOUNT.ID).requireValue(),
                    code = record.get(GL_ACCOUNT.ACCOUNT_CODE).requireValue(),
                    name = record.get(GL_ACCOUNT.ACCOUNT_NAME).requireValue(),
                    accountClass =
                        AccountClass.valueOf(record.get(GL_ACCOUNT.ACCOUNT_CLASS).requireValue()),
                    status = GlAccountStatus.valueOf(record.get(GL_ACCOUNT.STATUS).requireValue()),
                    missing =
                        flags
                            .filter { record.get(it) == true }
                            .map { ClassificationScheme.valueOf(it.name) }
                            .toSet(),
                )
            }
    }

    override fun countIncomplete(query: IncompleteAccountsQuery): Long {
        val missing = missingColumns(query)
        if (missing.isEmpty()) return 0
        return dsl
            .fetchCount(GL_ACCOUNT, live(query.organisationId).and(DSL.or(missing.values)))
            .toLong()
    }

    private fun live(organisationId: UUID): Condition =
        GL_ACCOUNT.ORGANISATION_ID
            .eq(organisationId)
            .and(GL_ACCOUNT.ACCOUNT_USAGE.eq(AccountUsage.POSTABLE.name))
            .and(
                GL_ACCOUNT.STATUS.`in`(
                    GlAccountStatus.ACTIVE.name,
                    GlAccountStatus.INACTIVE.name,
                ),
            )

    /**
     * For each asked scheme, the condition that an account takes it and has no row under it
     * whose line code has a line of the pack in force: a replaced line's successor counts. The
     * classes come from [ClassificationScheme.appliesTo], so the rule has one source.
     */
    private fun missingColumns(
        query: IncompleteAccountsQuery,
    ): Map<ClassificationScheme, Condition> =
        query.schemes.sortedBy(ClassificationScheme::ordinal).associateWith { scheme ->
            val classes = AccountClass.entries.filter { scheme.appliesTo(it) }.map { it.name }
            GL_ACCOUNT.ACCOUNT_CLASS.`in`(classes).and(DSL.notExists(holds(query, scheme)))
        }

    private fun holds(
        query: IncompleteAccountsQuery,
        scheme: ClassificationScheme,
    ): Select<*> {
        val named = REPORTING_LINE.`as`("named")
        return DSL
            .selectOne()
            .from(GL_ACCOUNT_CLASSIFICATION)
            .join(named)
            .on(named.ID.eq(GL_ACCOUNT_CLASSIFICATION.REPORTING_LINE_ID))
            .join(REPORTING_LINE)
            .on(sameCode(named))
            .where(GL_ACCOUNT_CLASSIFICATION.ORGANISATION_ID.eq(GL_ACCOUNT.ORGANISATION_ID))
            .and(GL_ACCOUNT_CLASSIFICATION.GL_ACCOUNT_ID.eq(GL_ACCOUNT.ID))
            .and(GL_ACCOUNT_CLASSIFICATION.SCHEME.eq(scheme.name))
            .and(inForceOf(query.packId, query.asOf))
    }

    /** The lines with the code of [named]: that line itself, or the ones that replaced it. */
    private fun sameCode(named: ReportingLineTable): Condition =
        REPORTING_LINE.PACK_ID
            .eq(named.PACK_ID)
            .and(REPORTING_LINE.SCHEME.eq(named.SCHEME))
            .and(REPORTING_LINE.STATEMENT_CODE.eq(named.STATEMENT_CODE))
            .and(REPORTING_LINE.LINE_CODE.eq(named.LINE_CODE))

    private fun inForceOf(
        packId: UUID,
        asOf: LocalDate,
    ): Condition =
        REPORTING_LINE.PACK_ID
            .eq(packId)
            .and(REPORTING_LINE.EFFECTIVE_FROM.le(asOf))
            .and(REPORTING_LINE.EFFECTIVE_TO.isNull.or(REPORTING_LINE.EFFECTIVE_TO.ge(asOf)))

    private fun keyOf(
        organisationId: UUID,
        accountId: UUID,
        item: AccountClassification,
    ): Condition =
        GL_ACCOUNT_CLASSIFICATION.ORGANISATION_ID
            .eq(organisationId)
            .and(GL_ACCOUNT_CLASSIFICATION.GL_ACCOUNT_ID.eq(accountId))
            .and(GL_ACCOUNT_CLASSIFICATION.SCHEME.eq(item.scheme.name))
            .and(GL_ACCOUNT_CLASSIFICATION.STATEMENT_CODE.eq(item.statementCode))
}
