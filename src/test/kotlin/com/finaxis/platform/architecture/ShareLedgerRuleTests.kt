package com.finaxis.platform.architecture

import com.finaxis.platform.shares.application.account.ShareLedgerPosting
import com.finaxis.platform.shares.application.account.ShareMovementService
import com.finaxis.platform.shares.application.account.ShareOpeningDetail
import com.finaxis.platform.shares.application.account.ShareOpeningService
import com.finaxis.platform.shares.application.account.ShareOpeningStore
import com.finaxis.platform.shares.application.account.SharePositionStore
import com.tngtech.archunit.core.domain.JavaClass
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * A share balance has one writer (ADR 0064 S12): only [ShareMovementService] moves an account or
 * posts for one, so that no other act of the module can change a balance without its journal. The
 * one exception is an opening batch (S7), whose journal accounting posts itself.
 */
class ShareLedgerRuleTests {
    @Test
    fun `only the movement service and an opening use what moves a balance`() {
        val movements = ShareMovementService::class.java.name
        val opening =
            setOf(ShareOpeningService::class.java.name, ShareOpeningDetail::class.java.name)

        assertEquals(setOf(movements), usersOf(ShareLedgerPosting::class.java))
        assertEquals(opening + movements, usersOf(SharePositionStore::class.java))
        assertEquals(opening, usersOf(ShareOpeningStore::class.java))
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
