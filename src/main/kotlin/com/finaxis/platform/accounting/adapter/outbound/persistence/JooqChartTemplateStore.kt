package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.template.ChartTemplateFilter
import com.finaxis.platform.accounting.application.template.ChartTemplateStore
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.ChartTemplate
import com.finaxis.platform.accounting.domain.ChartTemplateAccount
import com.finaxis.platform.accounting.domain.ChartTemplateStatus
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.jooq.tables.records.ChartTemplateAccountRecord
import com.finaxis.platform.jooq.tables.records.ChartTemplateRecord
import com.finaxis.platform.jooq.tables.references.CHART_TEMPLATE
import com.finaxis.platform.jooq.tables.references.CHART_TEMPLATE_ACCOUNT
import org.jooq.Condition
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.util.UUID

/** The `chart_template` adapter (`V73`): reads only, as the application role may do no more. */
@Component
class JooqChartTemplateStore(
    private val dsl: DSLContext,
    private val objectMapper: ObjectMapper,
) : ChartTemplateStore {
    override fun find(templateId: UUID): ChartTemplate? =
        dsl
            .selectFrom(CHART_TEMPLATE)
            .where(CHART_TEMPLATE.ID.eq(templateId))
            .fetchOne()
            ?.let(::toTemplate)

    override fun list(
        filter: ChartTemplateFilter,
        offset: Long,
        limit: Int,
    ): List<ChartTemplate> =
        dsl
            .selectFrom(CHART_TEMPLATE)
            .where(matching(filter))
            .orderBy(CHART_TEMPLATE.CODE, CHART_TEMPLATE.VERSION_NUMBER, CHART_TEMPLATE.ID)
            .limit(limit)
            .offset(offset)
            .fetch()
            .map(::toTemplate)

    override fun count(filter: ChartTemplateFilter): Long =
        dsl.fetchCount(CHART_TEMPLATE, matching(filter)).toLong()

    override fun accountsOf(templateId: UUID): List<ChartTemplateAccount> =
        accounts(templateId).fetch().map(::toAccount)

    override fun accountPage(
        templateId: UUID,
        offset: Long,
        limit: Int,
    ): List<ChartTemplateAccount> =
        accounts(templateId)
            .limit(limit)
            .offset(offset)
            .fetch()
            .map(::toAccount)

    override fun accountCount(templateId: UUID): Long =
        dsl
            .fetchCount(
                CHART_TEMPLATE_ACCOUNT,
                CHART_TEMPLATE_ACCOUNT.CHART_TEMPLATE_ID.eq(templateId),
            ).toLong()

    private fun accounts(templateId: UUID) =
        dsl
            .selectFrom(CHART_TEMPLATE_ACCOUNT)
            .where(CHART_TEMPLATE_ACCOUNT.CHART_TEMPLATE_ID.eq(templateId))
            .orderBy(CHART_TEMPLATE_ACCOUNT.SORT_ORDER, CHART_TEMPLATE_ACCOUNT.ACCOUNT_CODE)

    private fun matching(filter: ChartTemplateFilter): List<Condition> =
        listOfNotNull(
            filter.packId?.let { CHART_TEMPLATE.PACK_ID.eq(it) },
            filter.status?.let { CHART_TEMPLATE.STATUS.eq(it.name) },
            filter.effectiveOnOrBefore?.let { CHART_TEMPLATE.EFFECTIVE_FROM.le(it) },
        )

    private fun toTemplate(record: ChartTemplateRecord) =
        ChartTemplate(
            id = record.id.requireValue(),
            packId = record.packId.requireValue(),
            code = record.code.requireValue(),
            versionNumber = record.versionNumber.requireValue(),
            name = record.name.requireValue(),
            status = ChartTemplateStatus.valueOf(record.status.requireValue()),
            effectiveFrom = record.effectiveFrom.requireValue(),
        )

    private fun toAccount(record: ChartTemplateAccountRecord): ChartTemplateAccount {
        val code = record.accountCode.requireValue()
        return try {
            ChartTemplateAccount(
                accountCode = code,
                parentCode = record.parentCode,
                accountClass = AccountClass.valueOf(record.accountClass.requireValue()),
                usage = AccountUsage.valueOf(record.accountUsage.requireValue()),
                isContraAccount = record.isContraAccount.requireValue(),
                manualPostingAllowed = record.manualPostingAllowed.requireValue(),
                isMonetary = record.isMonetary.requireValue(),
                controlSubledgerKind =
                    record.controlSubledgerKind?.let(ControlSubledgerKind::valueOf),
                designation = record.designation?.let(GlAccountDesignation::valueOf),
                balanceWatch = record.balanceWatch?.let(BalanceWatchKind::valueOf),
                names = names(record),
                classifications =
                    objectMapper
                        .readValue(record.classifications.requireValue().data(), LINES)
                        .mapKeys { ClassificationScheme.valueOf(it.key) },
                sortOrder = record.sortOrder.requireValue(),
            )
        } catch (ex: IllegalArgumentException) {
            throw unreadable(record, code, ex)
        } catch (ex: com.fasterxml.jackson.core.JacksonException) {
            throw unreadable(record, code, ex)
        }
    }

    /** The API's account-name rule, which no database constraint holds for a seeded template. */
    private fun names(record: ChartTemplateAccountRecord): Map<String, String> =
        objectMapper
            .readValue(record.names.requireValue().data(), NAMES)
            .mapValues { (language, name) ->
                require(!name.isNullOrBlank() && name.length <= MAXIMUM_NAME) {
                    "The $language name is blank or longer than $MAXIMUM_NAME characters."
                }
                name
            }

    private fun unreadable(
        record: ChartTemplateAccountRecord,
        code: String,
        cause: Exception,
    ) = IllegalStateException(
        "Chart template ${record.chartTemplateId} account $code does not parse.",
        cause,
    )

    private companion object {
        const val MAXIMUM_NAME = 200
        val NAMES = object : TypeReference<Map<String, String?>>() {}
        val LINES = object : TypeReference<Map<String, Map<String, String>>>() {}
    }
}
