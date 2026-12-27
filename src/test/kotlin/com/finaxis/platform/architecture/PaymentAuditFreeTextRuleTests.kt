package com.finaxis.platform.architecture

import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The payments module reaches `audit_event` through one door with no free-text parameter (ADR 0067,
 * the accounting precedent `AccountingAuditFreeTextRuleTests`): only the `*AuditCommands` objects
 * listed here build an audit command, only `record` and `recordIndependently` are called, and
 * nothing copies a finished command. Personal data in a row kept seven years cannot be redacted.
 */
class PaymentAuditFreeTextRuleTests {
    private val payments: List<JavaClass> =
        ProductionClasses.all.filter { it.packageName.startsWith(PAYMENTS_PACKAGE) }

    @Test
    fun `only the audit command factory builds an audit command in payments`() {
        val offenders =
            payments
                .filterNot { it.isFactory() }
                .flatMap { owner ->
                    owner.constructorCallsFromSelf
                        .filter { it.targetOwner.name == AUDIT_COMMAND }
                        .map { "${owner.name} line ${it.lineNumber}" }
                }

        assertEquals(emptyList(), offenders, "build payments audit commands with the factory only")
    }

    @Test
    fun `payments calls the audit service only with a finished command and never copies one`() {
        val offenders =
            payments.flatMap { owner ->
                owner.methodCallsFromSelf
                    .filter {
                        (
                            it.targetOwner.name == AUDIT_SERVICE &&
                                it.target.name !in FINISHED_COMMAND_METHODS
                        ) ||
                            (it.targetOwner.name == AUDIT_COMMAND && it.target.name in COPIES)
                    }.map { "${owner.name} line ${it.lineNumber} calls ${it.target.name}" }
            }

        assertEquals(emptyList(), offenders, "only record and recordIndependently, no copy")
    }

    @Test
    fun `the rules see the factory's constructor call and the service's record calls`() {
        // Non-vacuity: a rename would otherwise leave the rules above passing over nothing.
        assertTrue(
            payments.filter { it.isFactory() }.any { factory ->
                factory.constructorCallsFromSelf.any { it.targetOwner.name == AUDIT_COMMAND }
            },
            "the factory is expected to construct the AuditCommand",
        )
        assertTrue(
            payments.any { owner ->
                owner.methodCallsFromSelf.any {
                    it.targetOwner.name == AUDIT_SERVICE &&
                        it.target.name in FINISHED_COMMAND_METHODS
                }
            },
            "no payments class records an audit command",
        )
    }

    private fun JavaClass.isFactory(): Boolean =
        FACTORIES.any { name == it || name.startsWith("$it$") }

    private companion object {
        const val PAYMENTS_PACKAGE = "com.finaxis.platform.payments"
        const val AUDIT_COMMAND = "com.finaxis.platform.common.audit.AuditCommand"
        const val AUDIT_SERVICE = "com.finaxis.platform.common.audit.AuditService"

        /** None takes a free text; a new one is a reviewed addition. */
        val FACTORIES =
            listOf(
                "PaymentAuditCommands",
                "PayoutAuditCommands",
                "ReceiptAuditCommands",
                "TreasuryAuditCommands",
                "SuspenseAuditCommands",
                "TellerAuditCommands",
                "ReconciliationAuditCommands",
                "ChequeAuditCommands",
                "RemittanceAuditCommands",
            ).map { "$PAYMENTS_PACKAGE.application.$it" }

        val COPIES = setOf("copy", "copy${'$'}default")
        val FINISHED_COMMAND_METHODS = setOf("record", "recordIndependently")
    }
}
