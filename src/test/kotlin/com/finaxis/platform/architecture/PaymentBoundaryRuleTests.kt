package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.paymentboundary.ObligationCaller
import com.finaxis.platform.architecture.fixtures.paymentboundary.PaymentPortConsumer
import com.finaxis.platform.architecture.fixtures.paymentboundary.PaymentStoreConsumer
import com.finaxis.platform.architecture.fixtures.paymentboundary.ProductPortCaller
import com.finaxis.platform.architecture.fixtures.paymentboundary.ProductTableReader
import com.finaxis.platform.common.payments.ObligationProvider
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaMethodCall
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import kotlin.reflect.KClass
import kotlin.test.assertEquals

/**
 * Payments and the products meet in `common::payments` only (ADR 0067 M1, #569). Payments names no
 * product and touches no table but its own and the few it may; a product names nothing of
 * payments; and payments alone calls an [ObligationProvider], because a provider checks no
 * permission. Modulith holds the first for modules, but does not see a table, since `jooq` is
 * open to every module.
 *
 * Limit: a table named in raw SQL or through `DSL.table` leaves no type to see.
 */
class PaymentBoundaryRuleTests {
    private val fixtures by lazy {
        ClassFileImporter().importPackages(ObligationCaller::class.java.packageName)
    }

    @Test
    fun `payments names no product, and only payments calls a provider`() {
        listOf(
            namesNoProduct(IN_PAYMENTS),
            touchesNoForeignTable(IN_PAYMENTS),
            namesNoInternal(outside),
            callsNoProvider(outside),
        ).forEach { it.check(ProductionClasses.all) }
    }

    @Test
    fun `each rule refuses its own fixture alone`() {
        val any = DescribedPredicate.alwaysTrue<JavaClass>()
        assertRefuses(namesNoProduct(any), ProductPortCaller::class)
        assertRefuses(touchesNoForeignTable(any), ProductTableReader::class)
        assertRefuses(namesNoInternal(any), PaymentStoreConsumer::class)
        assertRefuses(callsNoProvider(any), ObligationCaller::class)
    }

    private fun namesNoProduct(origin: DescribedPredicate<in JavaClass>): ArchRule =
        noClasses().that(origin).should().dependOnClassesThat(
            predicate("a module payments may not name") { type ->
                type.packageName.startsWith("$PLATFORM.") &&
                    ALLOWED.none { type.packageName == it || type.packageName.startsWith("$it.") }
            },
        )

    private fun touchesNoForeignTable(origin: DescribedPredicate<in JavaClass>): ArchRule =
        noClasses().that(origin).should().callMethodWhere(
            object : DescribedPredicate<JavaMethodCall>("a method returning a foreign table") {
                override fun test(input: JavaMethodCall): Boolean {
                    val table =
                        input.target.rawReturnType.name
                            .substringBefore('$')
                    return table.substringBeforeLast('.') == TABLES &&
                        table.substringAfterLast('.') !in PAYMENT_TABLES
                }
            },
        )

    private fun namesNoInternal(origin: DescribedPredicate<in JavaClass>): ArchRule =
        noClasses().that(origin).should().dependOnClassesThat(
            predicate("the internals of payments") { it.packageName.startsWith("$PAYMENTS.") },
        )

    private fun callsNoProvider(origin: DescribedPredicate<in JavaClass>): ArchRule =
        noClasses().that(origin).should().callMethodWhere(
            object : DescribedPredicate<JavaMethodCall>("a call of an obligation provider") {
                override fun test(input: JavaMethodCall) =
                    input.target.owner.isAssignableTo(ObligationProvider::class.java) &&
                        !input.originOwner.isAssignableTo(ObligationProvider::class.java) &&
                        !input.originOwner.name.startsWith(ObligationProvider::class.java.name)
            },
        )

    private fun assertRefuses(
        rule: ArchRule,
        offender: KClass<*>,
    ) {
        val report =
            rule
                .allowEmptyShould(true)
                .evaluate(fixtures)
                .failureReport.details
        val refused = FIXTURES.filter { type -> report.any { type.qualifiedName!! in it } }
        assertEquals(listOf(offender), refused, report.joinToString("\n"))
    }

    private val outside =
        predicate("classes outside payments") {
            it.packageName != PAYMENTS && !it.packageName.startsWith("$PAYMENTS.")
        }

    private companion object {
        const val PLATFORM = "com.finaxis.platform"
        const val PAYMENTS = "$PLATFORM.payments"
        const val TABLES = "$PLATFORM.jooq.tables"

        val IN_PAYMENTS =
            predicate("payments") {
                it.packageName == PAYMENTS || it.packageName.startsWith("$PAYMENTS.")
            }

        val FIXTURES =
            listOf(
                ProductPortCaller::class,
                ProductTableReader::class,
                ObligationCaller::class,
                PaymentStoreConsumer::class,
                PaymentPortConsumer::class,
            )

        /** Every module payments may depend on; a product never joins this list. */
        val ALLOWED =
            listOf("payments", "accounting", "member", "regulatory", "common", "jooq")
                .map { "$PLATFORM.$it" }

        /** The generated types of the tables payments owns. */
        val PAYMENT_TABLES =
            setOf(
                "CashTransfer",
                "CheckoffCycle",
                "CheckoffScheduleLine",
                "Cheque",
                "CheckoffRemittance",
                "CheckoffRemittanceLine",
                "DayEndCarryForward",
                "FileProfile",
                "MemberPayoutAccount",
                "PayoutBatch",
                "PayoutInstruction",
                "Receipt",
                "ReceiptAllocation",
                "ReceiptReversal",
                "SuspenseItem",
                "SuspenseResolution",
                "TellerApproval",
                "ReconciliationException",
                "SettlementAccount",
                "StatementImport",
                "StatementLine",
                "Till",
                "TillMovement",
                "TillSession",
            )

        fun predicate(
            description: String,
            matches: (JavaClass) -> Boolean,
        ) = object : DescribedPredicate<JavaClass>(description) {
            override fun test(input: JavaClass) = matches(input)
        }
    }
}
