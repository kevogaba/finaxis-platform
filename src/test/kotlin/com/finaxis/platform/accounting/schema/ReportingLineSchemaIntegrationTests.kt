package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture.LineRow
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_CLASSIFICATION
import com.finaxis.platform.jooq.tables.references.REPORTING_LINE
import com.finaxis.platform.regulatory.TestLicenceClasses
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/**
 * `V72` (#521, ADR 0061 D6, D7): the reporting lines and the account classifications refuse the
 * rows their CHECKs and keys exist to refuse, by name, and the application role keeps exactly the
 * privileges the migration grants. Lines are written as the owner: the application only reads them.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ReportingLineSchemaIntegrationTests(
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val ownerDsl = database.ownerDsl
    private val fixture = JournalSchemaFixture(dsl)
    private val lines = ReportingLineFixture(ownerDsl)
    private val packs = RegulatorySchemaFixture(dsl, ownerDsl)

    @Test
    fun `a line's scheme, statement, section, code, sign, labels, window and version are shaped`() {
        val packId = pack()

        lines.line(LineRow(packId, lineCode = "OK.1-A"))
        lines.line(LineRow(packId, scheme = "RETURN_LINE", statementCode = "FORM_1"))
        lines.line(LineRow(packId, scheme = "EQUITY_COMPONENT"))
        assertViolates("chk_reporting_line_scheme") {
            lines.line(LineRow(packId, scheme = "NOTES", statementCode = "NOTES"))
        }
        assertViolates("chk_reporting_line_statement") {
            lines.line(LineRow(packId, statementCode = "OTHER"))
        }
        assertViolates("chk_reporting_line_statement") {
            lines.line(LineRow(packId, scheme = "RETURN_LINE", statementCode = "form"))
        }
        assertViolates("chk_reporting_line_section") {
            lines.line(LineRow(packId, lineCode = "S1", section = null))
        }
        assertViolates("chk_reporting_line_section") {
            lines.line(LineRow(packId, lineCode = "S2", section = "OTHER"))
        }
        assertViolates("chk_reporting_line_section") {
            lines.line(LineRow(packId, scheme = "EQUITY_COMPONENT", section = "CASH"))
        }
        assertViolates("chk_reporting_line_code") {
            lines.line(LineRow(packId, lineCode = "lower"))
        }
        assertViolates("chk_reporting_line_sign") {
            lines.line(LineRow(packId, lineCode = "S3", sign = 0))
        }
        assertViolates("chk_reporting_line_labels") {
            lines.line(LineRow(packId, lineCode = "S4", labels = "{}"))
        }
        assertViolates("chk_reporting_line_labels") {
            lines.line(LineRow(packId, lineCode = "S5", labels = "[1]"))
        }
        assertViolates("chk_reporting_line_labels") {
            lines.line(LineRow(packId, lineCode = "S8", labels = """{"en":{"short":"Cash"}}"""))
        }
        assertViolates("chk_reporting_line_labels") {
            lines.line(LineRow(packId, lineCode = "S9", labels = """{"en":["Cash"]}"""))
        }
        assertViolates("chk_reporting_line_window") {
            lines.line(
                LineRow(
                    packId,
                    lineCode = "S6",
                    effectiveFrom = DAY,
                    effectiveTo = DAY.minusDays(1),
                ),
            )
        }
        assertViolates("chk_reporting_line_version") {
            lines.line(LineRow(packId, lineCode = "S7", rowVersion = -1))
        }
    }

    @Test
    fun `a parent is a line of the same pack, scheme and form, and never the line itself`() {
        val packId = pack()
        val parent = lines.line(LineRow(packId, scheme = "RETURN_LINE", statementCode = "F1"))

        lines.line(
            LineRow(
                packId,
                scheme = "RETURN_LINE",
                statementCode = "F1",
                lineCode = "CHILD",
                parentLineId = parent,
            ),
        )
        assertViolates("fk_reporting_line_parent") {
            lines.line(
                LineRow(
                    packId,
                    scheme = "RETURN_LINE",
                    statementCode = "F2",
                    lineCode = "OTHER_FORM",
                    parentLineId = parent,
                ),
            )
        }
        assertViolates("fk_reporting_line_parent") {
            lines.line(LineRow(packId, lineCode = "OTHER_SCHEME", parentLineId = parent))
        }
        assertViolates("fk_reporting_line_parent") {
            lines.line(
                LineRow(
                    pack(),
                    scheme = "RETURN_LINE",
                    statementCode = "F1",
                    lineCode = "OTHER_PACK",
                    parentLineId = parent,
                ),
            )
        }
        assertViolates("chk_reporting_line_parent") {
            ownerDsl
                .update(REPORTING_LINE)
                .set(REPORTING_LINE.PARENT_LINE_ID, parent)
                .where(REPORTING_LINE.ID.eq(parent))
                .execute()
        }
    }

    @Test
    fun `one code's windows do not overlap, but adjacent ones and other packs are admitted`() {
        val packId = pack()
        lines.line(LineRow(packId, effectiveFrom = DAY, effectiveTo = DAY.plusDays(10)))

        lines.line(LineRow(packId, effectiveFrom = DAY.plusDays(11)))
        lines.line(LineRow(pack(), effectiveFrom = DAY))
        assertViolates("ex_reporting_line_no_overlap") {
            lines.line(LineRow(packId, effectiveFrom = DAY.plusDays(10)))
        }
    }

    @Test
    fun `an account is classified once per scheme and form, under a line of the same two`() {
        val tenant = fixture.createTenant("classification-shape")
        val organisationId = tenant.organisationId
        val account = tenant.debitAccountId
        val packId = pack()
        val cash = lines.line(LineRow(packId))
        val formOne = lines.line(LineRow(packId, scheme = "RETURN_LINE", statementCode = "F1"))
        val formTwo = lines.line(LineRow(packId, scheme = "RETURN_LINE", statementCode = "F2"))

        classify(organisationId, account, cash)
        classify(organisationId, account, formOne, "RETURN_LINE", "F1")
        classify(organisationId, account, formTwo, "RETURN_LINE", "F2")
        assertViolates("uq_gl_account_classification_scheme") {
            classify(organisationId, account, formOne, "RETURN_LINE", "F1")
        }
        assertViolates("fk_gl_account_classification_line") {
            classify(organisationId, tenant.creditAccountId, cash, "EQUITY_COMPONENT")
        }
        assertViolates("fk_gl_account_classification_line") {
            classify(organisationId, tenant.creditAccountId, formOne, "RETURN_LINE", "F2")
        }
        assertViolates("fk_gl_account_classification_account") {
            classify(fixture.createOrganisation("classification-other"), account, cash)
        }
    }

    @Test
    fun `the application reads lines only and writes classifications but not their identity`() {
        val tenant = fixture.createTenant("classification-privilege")
        val packId = pack()
        val line = lines.line(LineRow(packId))

        assertPrivilegeRefused("INSERT reporting_line") {
            ReportingLineFixture(dsl).line(LineRow(packId, lineCode = "APP"))
        }
        assertPrivilegeRefused("UPDATE reporting_line") {
            dsl.update(REPORTING_LINE).set(REPORTING_LINE.SORT_ORDER, 2).execute()
        }
        assertPrivilegeRefused("DELETE reporting_line") {
            dsl.deleteFrom(REPORTING_LINE).execute()
        }
        classify(tenant.organisationId, tenant.debitAccountId, line)
        assertPrivilegeRefused("UPDATE gl_account_classification.scheme") {
            dsl
                .update(GL_ACCOUNT_CLASSIFICATION)
                .set(GL_ACCOUNT_CLASSIFICATION.SCHEME, "RETURN_LINE")
                .execute()
        }
        val deleted =
            dsl
                .deleteFrom(GL_ACCOUNT_CLASSIFICATION)
                .where(GL_ACCOUNT_CLASSIFICATION.ORGANISATION_ID.eq(tenant.organisationId))
                .execute()
        assertEquals(1, deleted)
    }

    private fun pack(): UUID =
        packs.insertPackRow(
            RegulatorySchemaFixture.PackDraft(
                marketCode = "XI",
                licenceClass = TestLicenceClasses.next(),
            ),
        )

    private fun classify(
        organisationId: UUID,
        accountId: UUID,
        lineId: UUID,
        scheme: String = "CASH_FLOW",
        statementCode: String = scheme,
    ) = ReportingLineFixture.classification(
        dsl,
        organisationId,
        accountId,
        lineId,
        scheme to statementCode,
    )

    private companion object {
        val DAY: LocalDate = LocalDate.of(2090, 1, 1)
    }
}
