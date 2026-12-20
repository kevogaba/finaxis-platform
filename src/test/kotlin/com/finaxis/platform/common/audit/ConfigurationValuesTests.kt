package com.finaxis.platform.common.audit

import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The value encoding of ERD "Writing a change row", decision F, and the diff that decides whether a
 * change exists.
 */
class ConfigurationValuesTests {
    @Test
    fun `values normalise to json friendly forms`() {
        val id = uuidV7()
        assertEquals("x", ConfigurationValues.normalise("x"))
        assertEquals(true, ConfigurationValues.normalise(true))
        assertEquals(7L, ConfigurationValues.normalise(7))
        assertEquals("100", ConfigurationValues.normalise(BigDecimal("100.000000")))
        assertEquals("0.25", ConfigurationValues.normalise(BigDecimal("0.250")))
        assertEquals(id.toString(), ConfigurationValues.normalise(id))
        assertEquals("05-03-2027", ConfigurationValues.normalise(LocalDate.of(2027, 3, 5)))
        assertEquals("DEBIT", ConfigurationValues.normalise(NormalSide.DEBIT))
        assertEquals(
            listOf(mapOf("a" to 1L)),
            ConfigurationValues.normalise(listOf(mapOf("a" to 1))),
        )
        assertNull(ConfigurationValues.normalise(null))
    }

    @Test
    fun `a map keeps its insertion order`() {
        val normalised = ConfigurationValues.normalise(linkedMapOf("b" to 1, "a" to 2))
        assertEquals(listOf("b", "a"), (normalised as Map<*, *>).keys.toList())
    }

    @Test
    fun `an unsupported type is refused without showing the value`() {
        val failure =
            assertFailsWith<IllegalArgumentException> {
                ConfigurationValues.normalise(StringBuilder("secret"))
            }
        assertFalse(failure.message!!.contains("secret"))
    }

    @Test
    fun `a map with a non-string key is refused`() {
        assertFailsWith<IllegalArgumentException> {
            ConfigurationValues.normalise(mapOf(1 to "x"))
        }
    }

    @Test
    fun `a decimal's scale is not a change`() {
        assertNull(
            ColumnChange.diff("amount_percentage", BigDecimal("100"), BigDecimal("100.000000")),
        )
        val change = ColumnChange.diff("account_name", "Cash", "Bank")!!
        assertEquals(ConfigurationChangeKind.MODIFY, change.kind)
        assertEquals("Cash", change.oldValue)
        assertEquals("Bank", change.newValue)
    }

    @Test
    fun `a sensitive column holds the mask on every present side, never the raw value`() {
        val modified = ColumnChange.modified("api_key", "secret-a", "secret-b", sensitive = true)
        assertEquals(ConfigurationValues.MASK, modified.oldValue)
        assertEquals(ConfigurationValues.MASK, modified.newValue)
        assertTrue(modified.sensitive)
        assertFalse(modified.toString().contains("secret"))

        val added = ColumnChange.added("token", "secret-c", sensitive = true)
        assertNull(added.oldValue)
        assertEquals(ConfigurationValues.MASK, added.newValue)

        val deleted = ColumnChange.deleted("token", "secret-d", sensitive = true)
        assertEquals(ConfigurationValues.MASK, deleted.oldValue)
        assertNull(deleted.newValue)

        assertEquals(
            ConfigurationValues.MASK,
            ColumnChange.diff("api_key", "secret-a", "secret-b", sensitive = true)!!.newValue,
        )
    }

    @Test
    fun `a null old side with a new value is a modify with a json null old side`() {
        val change = ColumnChange.diff("note", null, "x")!!
        assertEquals(ConfigurationChangeKind.MODIFY, change.kind)
        assertNull(change.oldValue)
        assertEquals("x", change.newValue)
    }

    private enum class NormalSide { DEBIT, CREDIT }
}
