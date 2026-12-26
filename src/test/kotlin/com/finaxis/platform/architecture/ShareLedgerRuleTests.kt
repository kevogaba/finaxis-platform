package com.finaxis.platform.architecture

import com.finaxis.platform.shares.application.account.ShareLedgerPosting
import com.finaxis.platform.shares.application.account.ShareMovementService
import com.finaxis.platform.shares.application.account.SharePositionStore
import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A share balance has one writer (ADR 0064 S12): only [ShareMovementService] moves an account or
 * posts for one, so that no other act of the module can change a balance without its journal.
 */
class ShareLedgerRuleTests {
    @Test
    fun `only the movement service uses the position store and the ledger`() {
        listOf(SharePositionStore::class.java, ShareLedgerPosting::class.java).forEach { guarded ->
            assertEquals(
                setOf(ShareMovementService::class.java.name),
                usersOf(guarded),
                "users of ${guarded.simpleName}",
            )
        }
    }

    /** The classes that depend on [guarded], but for itself and what implements it. */
    private fun usersOf(guarded: Class<*>): Set<String> =
        ProductionClasses.all
            .get(guarded)
            .directDependenciesToSelf
            .map { it.originClass.outermost() }
            .filterNot { it.isEquivalentTo(guarded) || it.isAssignableTo(guarded) }
            .map { it.name }
            .toSet()

    private fun JavaClass.outermost(): JavaClass =
        generateSequence(this) { it.enclosingClass.orElse(null) }.last()
}
