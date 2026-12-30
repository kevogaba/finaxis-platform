package com.finaxis.platform.member.application.exit

import com.finaxis.platform.member.MemberExitClearance
import com.finaxis.platform.member.MemberExitFacts
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** What one product says of an exit: its code and its reason codes. */
data class ProductClearance(
    val product: String,
    val reasons: List<String>,
) {
    /** True when the product lets the member go. */
    val cleared: Boolean
        get() = reasons.isEmpty()
}

private val CODE = Regex("[a-z0-9_.]{1,60}")

/** Every [MemberExitClearance] provider, asked and settled in the order of their product codes. */
@Component
class MemberExitClearances(
    providers: List<MemberExitClearance>,
) {
    private val providers = providers.sortedBy { it.product }

    init {
        val products = providers.map { it.product }
        require(products.all(CODE::matches) && products.size == products.toSet().size) {
            "Each exit clearance names its own product code."
        }
    }

    /** What every product says of [exit]. */
    fun ask(exit: MemberExitFacts): List<ProductClearance> =
        providers.map { provider ->
            val reasons = provider.blockers(exit).sorted()
            check(reasons.all(CODE::matches)) {
                "The clearance of ${provider.product} answered something that is not a code."
            }
            ProductClearance(provider.product, reasons)
        }

    /** The first day by which a product has to pay the member of [exit], or null. */
    fun dueOn(exit: MemberExitFacts): LocalDate? =
        providers.mapNotNull { it.dueOn(exit) }.minOrNull()

    /** Has every product settle, in the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun settle(
        exit: MemberExitFacts,
        actorId: UUID,
    ) = providers.forEach { it.settle(exit, actorId) }
}
