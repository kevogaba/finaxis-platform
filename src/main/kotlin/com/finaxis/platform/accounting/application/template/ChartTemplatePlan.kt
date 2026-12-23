package com.finaxis.platform.accounting.application.template

import com.finaxis.platform.accounting.domain.ChartTemplateAccount

/**
 * The order an adoption creates a template's accounts in (ADR 0061 B8): a parent is created and
 * approved before any child of it, and siblings follow their sort order, then their code.
 */
object ChartTemplatePlan {
    private val ORDER =
        compareBy(ChartTemplateAccount::sortOrder, ChartTemplateAccount::accountCode)

    /** [accounts] in creation order; a cycle is an [IllegalStateException]. */
    fun of(accounts: List<ChartTemplateAccount>): List<ChartTemplateAccount> {
        val children = accounts.groupBy { it.parentCode }
        val planned = ArrayList<ChartTemplateAccount>(accounts.size)
        val stack = ArrayDeque<ChartTemplateAccount>()

        fun push(parent: String?) {
            children[parent]
                .orEmpty()
                .sortedWith(ORDER)
                .asReversed()
                .forEach(stack::addLast)
        }
        push(null)
        while (stack.isNotEmpty()) {
            val next = stack.removeLast()
            planned += next
            push(next.accountCode)
        }
        check(planned.size == accounts.size) {
            "A chart template's parent codes form a cycle or name no account of it."
        }
        return planned
    }
}
