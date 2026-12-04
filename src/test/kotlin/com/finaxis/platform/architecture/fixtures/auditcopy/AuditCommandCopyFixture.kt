package com.finaxis.platform.architecture.fixtures.auditcopy

import com.finaxis.platform.common.audit.AuditCommand

/**
 * Non-compliant: takes a finished audit command and copies a reason, a before and an after onto
 * it, the way an accounting writer could have gone around `AccountingAuditCommands` (#386).
 * `AccountingAuditFreeTextRuleTests` must find this call, which proves its copy rule bites.
 */
class AuditCommandCopyFixture {
    /** Re-adds the three free-text fields the factory deliberately has no parameter for. */
    fun withFreeText(command: AuditCommand): AuditCommand =
        command.copy(
            reason = "typed by a person",
            before = mapOf("narrative" to "old"),
            after = mapOf("narrative" to "new"),
        )
}
