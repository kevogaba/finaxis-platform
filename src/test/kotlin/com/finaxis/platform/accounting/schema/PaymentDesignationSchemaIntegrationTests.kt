package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import java.util.UUID

/**
 * The three designations of `V113` (#568, ADR 0067 M2) on the context's schema, with a violation
 * injected for each part of their shape and for the one-holder rule.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PaymentDesignationSchemaIntegrationTests(
    private val jdbcTemplate: JdbcTemplate,
) {
    private val chart = AccountingSchemaFixture(jdbcTemplate)

    @Test
    fun `a clearing account is a plain, postable asset or liability watched as clearing`() {
        val organisationId = chart.createOrganisation("v112-clearing-shape")
        listOf("RECEIPTS_CLEARING", "PAYOUTS_CLEARING").forEachIndexed { index, designation ->
            // A watched account already has to be one of these (V56), which is reported first.
            listOf(
                Shape(accountClass = "EQUITY"),
                Shape(accountClass = "INCOME"),
                Shape(usage = "HEADER"),
                Shape(controlKind = "SUSPENSE"),
            ).forEach { shape ->
                assertViolates("chk_gl_account_balance_watch_shape") {
                    insert(organisationId, "11$index", designation, shape)
                }
            }
            listOf(
                Shape(contra = true),
                Shape(manual = true),
                Shape(watch = "SUSPENSE"),
                Shape(watch = null),
            ).forEach { shape ->
                assertViolates(CLEARING_SHAPE) {
                    insert(organisationId, "11$index", designation, shape)
                }
            }
            insert(organisationId, "20$index", designation, Shape(accountClass = "LIABILITY"))
            assertViolates("uq_gl_account_designation") {
                insert(organisationId, "10$index", designation, Shape())
            }
        }
        insert(
            chart.createOrganisation("v112-clearing-asset"),
            "100",
            "RECEIPTS_CLEARING",
            Shape(),
        )
    }

    @Test
    fun `cash over and short is a plain, postable income or expense account`() {
        val organisationId = chart.createOrganisation("v112-over-short-shape")
        val plain = Shape(accountClass = "EXPENSE", watch = null)
        listOf(
            plain.copy(accountClass = "ASSET"),
            plain.copy(accountClass = "EQUITY"),
            plain.copy(usage = "HEADER"),
            plain.copy(contra = true),
            plain.copy(manual = true),
        ).forEach { shape ->
            assertViolates("chk_gl_account_designation_cash_over_short") {
                insert(organisationId, "510", OVER_SHORT, shape)
            }
        }
        insert(organisationId, "500", OVER_SHORT, plain)
        insert(
            chart.createOrganisation("v112-over-short-income"),
            "400",
            OVER_SHORT,
            plain.copy(accountClass = "INCOME"),
        )
    }

    private data class Shape(
        val accountClass: String = "ASSET",
        val usage: String = "POSTABLE",
        val contra: Boolean = false,
        val manual: Boolean = false,
        val controlKind: String? = null,
        val watch: String? = "CLEARING",
    )

    /** The shared fixture sets no balance watch, which a clearing account must carry. */
    private fun insert(
        organisationId: UUID,
        code: String,
        designation: String,
        shape: Shape,
    ) {
        jdbcTemplate.update(
            """
            INSERT INTO gl_account (
                organisation_id, account_code, account_name, account_class, account_usage,
                is_contra_account, manual_posting_allowed, status, currency_code, designation,
                is_control_account, control_subledger_kind, is_monetary, balance_watch,
                created_at, updated_at
            )
            VALUES (?, ?, 'Designated', ?, ?, ?, ?, 'ACTIVE', 'KES', ?, ?, ?, FALSE, ?, NOW(), NOW())
            """.trimIndent(),
            organisationId,
            code,
            shape.accountClass,
            shape.usage,
            shape.contra,
            shape.manual,
            designation,
            shape.controlKind != null,
            shape.controlKind,
            shape.watch,
        )
    }

    private companion object {
        const val CLEARING_SHAPE = "chk_gl_account_designation_payments_clearing"
        const val OVER_SHORT = "CASH_OVER_SHORT"
    }
}
