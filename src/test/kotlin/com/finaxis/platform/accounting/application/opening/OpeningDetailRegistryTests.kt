package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.OpeningDetailPosting
import com.finaxis.platform.accounting.OpeningDetailTotal
import com.finaxis.platform.accounting.OpeningSubledgerDetail
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The one-provider-per-class rule of the opening-batch detail registry (#520, B5). */
class OpeningDetailRegistryTests {
    @Test
    fun `an empty registry answers no provider for any class`() {
        val registry = OpeningDetailRegistry(emptyList())

        assertNull(registry.providerFor(ControlSubledgerKind.SAVINGS_DEPOSITS))
        assertEquals(emptyList(), registry.providers)
    }

    @Test
    fun `a provider is found by its class and no other`() {
        val savings = provider(ControlSubledgerKind.SAVINGS_DEPOSITS)
        val registry = OpeningDetailRegistry(listOf(savings))

        assertSame(savings, registry.providerFor(ControlSubledgerKind.SAVINGS_DEPOSITS))
        assertNull(registry.providerFor(ControlSubledgerKind.LOAN_PRINCIPAL))
    }

    @Test
    fun `two providers of different classes coexist`() {
        val savings = provider(ControlSubledgerKind.SAVINGS_DEPOSITS)
        val loans = provider(ControlSubledgerKind.LOAN_PRINCIPAL)
        val registry = OpeningDetailRegistry(listOf(savings, loans))

        assertSame(savings, registry.providerFor(ControlSubledgerKind.SAVINGS_DEPOSITS))
        assertSame(loans, registry.providerFor(ControlSubledgerKind.LOAN_PRINCIPAL))
        assertEquals(listOf(savings, loans), registry.providers)
    }

    @Test
    fun `two providers claiming one class are refused at construction`() {
        assertFailsWith<IllegalArgumentException> {
            OpeningDetailRegistry(
                listOf(
                    provider(ControlSubledgerKind.SAVINGS_DEPOSITS),
                    provider(ControlSubledgerKind.SAVINGS_DEPOSITS),
                ),
            )
        }
    }

    private fun provider(kind: ControlSubledgerKind): OpeningSubledgerDetail =
        object : OpeningSubledgerDetail {
            override val kind = kind

            override fun totals(
                organisationId: UUID,
                batchId: UUID,
            ): List<OpeningDetailTotal> = emptyList()

            override fun posted(posting: OpeningDetailPosting) = Unit

            override fun reversed(posting: OpeningDetailPosting) = Unit
        }
}
