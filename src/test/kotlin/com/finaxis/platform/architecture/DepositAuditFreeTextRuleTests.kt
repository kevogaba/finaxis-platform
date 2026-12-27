package com.finaxis.platform.architecture

import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The deposits module reaches `audit_event` through one door with no free-text parameter (ADR 0068,
 * the accounting precedent `AccountingAuditFreeTextRuleTests`): only `DepositAuditCommands` builds
 * an audit command, only `record` and `recordIndependently` are called, and nothing copies a
 * finished command. Personal data in a row kept seven years cannot be redacted.
 */
class DepositAuditFreeTextRuleTests {
    private val deposits: List<JavaClass> =
        ProductionClasses.all.filter { it.packageName.startsWith(DEPOSITS_PACKAGE) }

    @Test
    fun `only the audit command factory builds an audit command in deposits`() {
        val offenders =
            deposits
                .filterNot { it.isFactory() }
                .flatMap { owner ->
                    owner.constructorCallsFromSelf
                        .filter { it.targetOwner.name == AUDIT_COMMAND }
                        .map { "${owner.name} line ${it.lineNumber}" }
                }

        assertEquals(emptyList(), offenders, "build deposits audit commands with the factory only")
    }

    @Test
    fun `deposits calls the audit service only with a finished command and never copies one`() {
        val offenders =
            deposits.flatMap { owner ->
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
            deposits.filter { it.isFactory() }.any { factory ->
                factory.constructorCallsFromSelf.any { it.targetOwner.name == AUDIT_COMMAND }
            },
            "the factory is expected to construct the AuditCommand",
        )
        assertTrue(
            deposits.any { owner ->
                owner.methodCallsFromSelf.any {
                    it.targetOwner.name == AUDIT_SERVICE &&
                        it.target.name in FINISHED_COMMAND_METHODS
                }
            },
            "no deposits class records an audit command",
        )
    }

    private fun JavaClass.isFactory(): Boolean = name == FACTORY || name.startsWith("$FACTORY$")

    private companion object {
        const val DEPOSITS_PACKAGE = "com.finaxis.platform.deposits"
        const val FACTORY = "com.finaxis.platform.deposits.application.DepositAuditCommands"
        const val AUDIT_COMMAND = "com.finaxis.platform.common.audit.AuditCommand"
        const val AUDIT_SERVICE = "com.finaxis.platform.common.audit.AuditService"

        val COPIES = setOf("copy", "copy${'$'}default")
        val FINISHED_COMMAND_METHODS = setOf("record", "recordIndependently")
    }
}
