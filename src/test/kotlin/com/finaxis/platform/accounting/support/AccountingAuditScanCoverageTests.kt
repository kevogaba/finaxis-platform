package com.finaxis.platform.accounting.support

import com.finaxis.platform.accounting.domain.AccountingAuditActions
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The registry the free-text scan derives its families from is complete, and the families are the
 * ones intended (#386).
 *
 * [AccountingAuditScan] used to keep its own list of action prefixes, so an action added under a
 * new family was written to `audit_event` and never scanned. The prefixes are now derived from
 * [AccountingAuditActions.ALL], and `AccountingAuditCommands` refuses an action outside it, so
 * "every registered action falls in a scanned family" holds by construction and is not what these
 * tests prove. What has teeth: the declared constants equal [AccountingAuditActions.ALL] (a
 * constant added without its entry fails), and the derived family set is pinned (a new family, or
 * a typo that widens or narrows the scan, fails until this list is changed on review).
 */
class AccountingAuditScanCoverageTests {
    private val declared: Set<String> =
        AccountingAuditActions::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { it.get(null) as String }
            .toSet()

    @Test
    fun `the registry's set names every action constant it declares`() {
        assertTrue(declared.size >= MINIMUM_ACTIONS, "the reflection found only $declared")
        assertEquals(
            emptySet(),
            declared - AccountingAuditActions.ALL,
            "these accounting audit actions are declared but not in AccountingAuditActions.ALL, " +
                "so AccountingAuditCommands refuses them and the scan's families may miss them",
        )
        assertEquals(emptySet(), AccountingAuditActions.ALL - declared)
    }

    @Test
    fun `every accounting audit action falls in a family the scan reads`() {
        val unscanned =
            declared.filterNot { action ->
                AccountingAuditScan.ACCOUNTING_ACTION_PREFIXES.any { action.startsWith(it) }
            }

        assertEquals(emptyList(), unscanned, "accounting actions no scan prefix covers")
        assertEquals(
            setOf(
                "daily_balance.",
                "accounting_report.",
                "account_mapping.",
                "appropriation.",
                "balance_watch_threshold.",
                "chart_template.",
                "exchange_rate.",
                "exchange_rate_tolerance.",
                "fiscal_period.",
                "fiscal_year.",
                "fx_revaluation.",
                "gl_account.",
                "journal.",
                "opening_balance.",
                "posting_rule.",
                "reconciliation.",
            ),
            AccountingAuditScan.ACCOUNTING_ACTION_PREFIXES.toSet(),
            "the derived families are the ones the scan read before #386, plus #394's " +
                "fiscal_year., the trial-balance export's accounting_report. (ADR 0051) and " +
                "#444's exchange_rate. and exchange_rate_tolerance. and #445's fx_revaluation. " +
                "and #449's balance_watch_threshold. and #518's account_mapping. (ADR 0061) and " +
                "#520's opening_balance. (ADR 0061), #523's chart_template. and #524's " +
                "appropriation.",
        )
    }

    private companion object {
        /** The registry held eighteen actions before #386 added the routine ones. */
        const val MINIMUM_ACTIONS = 18
    }
}
