package com.finaxis.platform.accounting.application.template

import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.ChartTemplateAccount
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The order an adoption creates a template's accounts in (#523, ADR 0061 B8). */
class ChartTemplatePlanTests {
    @Test
    fun `parents come before children and siblings are by sort order then code`() {
        val planned =
            ChartTemplatePlan.of(
                listOf(
                    account("2100", "2000", 1),
                    account("1020", "1000", 2),
                    account("1010", "1000", 2),
                    account("2000", null, 20),
                    account("1000", null, 10),
                    account("1005", "1000", 1),
                    account("1006", "1005", 1),
                ),
            )

        assertEquals(
            listOf("1000", "1005", "1006", "1010", "1020", "2000", "2100"),
            planned.map { it.accountCode },
        )
    }

    @Test
    fun `a cycle is a defect in our data`() {
        assertFailsWith<IllegalStateException> {
            ChartTemplatePlan.of(
                listOf(account("1", "2", 1), account("2", "1", 1), account("3", null, 1)),
            )
        }
    }

    private fun account(
        code: String,
        parent: String?,
        sortOrder: Int,
    ) = ChartTemplateAccount(
        accountCode = code,
        parentCode = parent,
        accountClass = AccountClass.ASSET,
        usage = AccountUsage.POSTABLE,
        isContraAccount = false,
        manualPostingAllowed = true,
        isMonetary = true,
        controlSubledgerKind = null,
        designation = null,
        balanceWatch = null,
        names = mapOf("en" to code),
        classifications = emptyMap(),
        sortOrder = sortOrder,
    )
}
