package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberNumberFormat
import com.finaxis.platform.member.MemberNumberFormatLookup
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The bound on the taken-number search (#532). */
class MemberNumberAllocatorTests {
    private class Store(
        private val held: Long,
    ) : MemberNumberStore {
        var taken = 0L

        override fun peekNext(organisationId: UUID): Long = taken + 1

        override fun takeNext(organisationId: UUID): Long = ++taken

        override fun advanceTo(
            organisationId: UUID,
            atLeast: Long,
        ) = Unit

        override fun isTaken(
            organisationId: UUID,
            memberNumber: String,
        ): Boolean = memberNumber.toLong() <= held
    }

    private fun allocate(store: Store): String =
        MemberNumberAllocator(
            store,
            MemberNumberFormatLookup { _, _ -> MemberNumberFormat(null, null, 1) },
        ).allocate(UUID.randomUUID(), UUID.randomUUID())

    @Test
    fun `the last allowed skip still finds a number`() {
        val held = MemberNumberAllocator.MAX_SKIPS.toLong()

        assertEquals((held + 1).toString(), allocate(Store(held)))
    }

    @Test
    fun `one held number too many is refused`() {
        val store = Store(Long.MAX_VALUE)

        assertFailsWith<InvalidOperationException> { allocate(store) }
        assertEquals(MemberNumberAllocator.MAX_SKIPS + 1L, store.taken)
    }
}
