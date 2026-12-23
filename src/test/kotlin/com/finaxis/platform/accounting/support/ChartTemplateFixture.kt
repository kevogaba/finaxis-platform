package com.finaxis.platform.accounting.support

import com.finaxis.platform.common.id.uuidV7
import org.jooq.DSLContext
import java.time.LocalDate
import java.util.UUID

/** Writes chart templates as the owner, since only a migration writes them (`V73`). */
class ChartTemplateFixture(
    private val ownerDsl: DSLContext,
) {
    /** One account of a template; the defaults make a postable, manual, monetary asset. */
    data class AccountRow(
        val code: String,
        val parent: String? = null,
        val accountClass: String = "ASSET",
        val usage: String = "POSTABLE",
        val manual: Boolean = usage == "POSTABLE",
        val monetary: Boolean = true,
        val control: String? = null,
        val designation: String? = null,
        val watch: String? = null,
        val names: String = """{"en":"Account $code","sw":"Akaunti $code"}""",
        val classifications: String = "{}",
        val sortOrder: Int = 0,
    )

    /** Writes a template of [packId] with [accounts] and returns its id. */
    fun template(
        packId: UUID,
        accounts: List<AccountRow>,
        status: String = "ACTIVE",
        effectiveFrom: LocalDate = LocalDate.of(2000, 1, 1),
    ): UUID {
        val id = uuidV7()
        ownerDsl.execute(
            "INSERT INTO public.chart_template (id, pack_id, code, version_number, name, " +
                "status, effective_from, created_at, updated_at) VALUES (?, ?, ?, 1, " +
                "'Template', ?, ?::date, now(), now())",
            id,
            packId,
            "T" + id.toString().takeLast(SUFFIX).uppercase(),
            status,
            effectiveFrom.toString(),
        )
        // Parents first: the parent key is checked row by row.
        val written = mutableSetOf<String?>(null)
        var waiting = accounts
        while (waiting.isNotEmpty()) {
            val (ready, later) = waiting.partition { it.parent in written }
            check(ready.isNotEmpty()) { "A fixture account names no parent of its template." }
            ready.forEach { insert(id, it) }
            written += ready.map { it.code }
            waiting = later
        }
        return id
    }

    private fun insert(
        templateId: UUID,
        row: AccountRow,
    ) {
        ownerDsl.execute(
            "INSERT INTO public.chart_template_account (chart_template_id, account_code, " +
                "parent_code, account_class, account_usage, is_contra_account, " +
                "manual_posting_allowed, is_monetary, control_subledger_kind, designation, " +
                "balance_watch, names, classifications, sort_order, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, false, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, " +
                "now(), now())",
            templateId,
            row.code,
            row.parent,
            row.accountClass,
            row.usage,
            row.manual,
            row.monetary,
            row.control,
            row.designation,
            row.watch,
            row.names,
            row.classifications,
            row.sortOrder,
        )
    }

    private companion object {
        const val SUFFIX = 12
    }
}
