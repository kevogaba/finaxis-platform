package com.finaxis.platform.architecture

import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The lending module reaches `audit_event` through one door with no free-text parameter (ADR 0069,
 * the accounting precedent `AccountingAuditFreeTextRuleTests`): only `LendingAuditCommands` builds
 * an audit command, only `record` and `recordIndependently` are called, and nothing copies a
 * finished command. Personal data in a row kept seven years cannot be redacted.
 */
class LendingAuditFreeTextRuleTests {
    private val lending: List<JavaClass> =
        ProductionClasses.all.filter { it.packageName.startsWith(LENDING_PACKAGE) }

    @Test
    fun `only the audit command factory builds an audit command in lending`() {
        val offenders =
            lending
                .filterNot { it.isFactory() }
                .flatMap { owner ->
                    owner.constructorCallsFromSelf
                        .filter { it.targetOwner.name == AUDIT_COMMAND }
                        .map { "${owner.name} line ${it.lineNumber}" }
                }

        assertEquals(emptyList(), offenders, "build lending audit commands with the factory only")
    }

    @Test
    fun `lending calls the audit service only with a finished command and never copies one`() {
        val offenders =
            lending.flatMap { owner ->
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
            lending.filter { it.isFactory() }.any { factory ->
                factory.constructorCallsFromSelf.any { it.targetOwner.name == AUDIT_COMMAND }
            },
            "the factory is expected to construct the AuditCommand",
        )
        assertTrue(
            lending.any { owner ->
                owner.methodCallsFromSelf.any {
                    it.targetOwner.name == AUDIT_SERVICE &&
                        it.target.name in FINISHED_COMMAND_METHODS
                }
            },
            "no lending class records an audit command",
        )
    }

    private fun JavaClass.isFactory(): Boolean = name == FACTORY || name.startsWith("$FACTORY$")

    private companion object {
        const val LENDING_PACKAGE = "com.finaxis.platform.lending"
        const val FACTORY = "com.finaxis.platform.lending.application.LendingAuditCommands"
        const val AUDIT_COMMAND = "com.finaxis.platform.common.audit.AuditCommand"
        const val AUDIT_SERVICE = "com.finaxis.platform.common.audit.AuditService"

        val COPIES = setOf("copy", "copy${'$'}default")
        val FINISHED_COMMAND_METHODS = setOf("record", "recordIndependently")
    }
}
