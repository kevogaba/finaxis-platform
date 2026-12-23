package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.common.id.uuidV7
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID

/**
 * `V73` (#523, ADR 0061 D8, B8): the chart templates, their accounts, the adoption request and its
 * log refuse the rows their CHECKs and keys exist to refuse, by name, and the application role
 * keeps exactly the privileges the migration grants: it reads templates and writes the adoption's
 * decision columns only. Templates are written as the owner, as only a migration writes them, and
 * removed again after each test.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ChartTemplateSchemaIntegrationTests(
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val owner = database.ownerDsl
    private val fixture = JournalSchemaFixture(dsl)
    private val templates = mutableListOf<UUID>()
    private val organisations = mutableListOf<UUID>()

    @AfterEach
    fun removePlantedRows() {
        organisations.forEach { organisationId ->
            owner.execute(
                "DELETE FROM public.chart_template_adoption_transition_log " +
                    "WHERE organisation_id = ?",
                organisationId,
            )
            owner.execute(
                "DELETE FROM public.chart_template_adoption WHERE organisation_id = ?",
                organisationId,
            )
        }
        templates.forEach { id ->
            owner.execute(
                "DELETE FROM public.chart_template_account WHERE chart_template_id = ?",
                id,
            )
            owner.execute("DELETE FROM public.chart_template WHERE id = ?", id)
        }
        organisations.clear()
        templates.clear()
    }

    @Test
    fun `a template's code, version, name and status are shaped, one active per code`() {
        template(code = "SACCO", version = 1)
        assertViolates("uq_chart_template_active") { template(code = "SACCO", version = 2) }
        template(code = "SACCO", version = 2, status = "RETIRED")
        assertViolates("uq_chart_template_version") {
            template(code = "SACCO", version = 2, status = "RETIRED")
        }
        assertViolates("chk_chart_template_code") { template(code = "lower") }
        assertViolates("chk_chart_template_version_number") { template(version = 0) }
        assertViolates("chk_chart_template_name") { template(name = "   ") }
        assertViolates("chk_chart_template_status") { template(status = "DRAFT") }
    }

    @Test
    fun `a template account is shaped and its parent is an account of the same template`() {
        val templateId = template()
        account(templateId, "1000", Account(usage = "HEADER"))
        account(templateId, "1010", Account(parent = "1000"))

        assertViolates("uq_chart_template_account_code") { account(templateId, "1010") }
        assertViolates("fk_chart_template_account_parent") {
            account(templateId, "1020", Account(parent = "9999"))
        }
        val other = template(code = "OTHER")
        assertViolates("fk_chart_template_account_parent") {
            account(other, "1030", Account(parent = "1000"))
        }
        assertViolates("chk_chart_template_account_parent") {
            account(templateId, "1040", Account(parent = "1040"))
        }
        assertViolates("chk_chart_template_account_code") { account(templateId, "10 10") }
        assertViolates("chk_chart_template_account_class") {
            account(templateId, "1050", Account(accountClass = "OTHER"))
        }
        assertViolates("chk_chart_template_account_usage") {
            account(templateId, "1060", Account(usage = "OTHER"))
        }
        assertViolates("chk_chart_template_account_watch") {
            account(templateId, "1070", Account(watch = "OTHER"))
        }
        assertViolates("chk_chart_template_account_names") {
            account(templateId, "1080", Account(names = "{}"))
        }
        assertViolates("chk_chart_template_account_classifications") {
            account(templateId, "1090", Account(classifications = "[]"))
        }
    }

    @Test
    fun `an adoption is decided whole, by someone else, and counts only when approved`() {
        val templateId = template()
        adoption(templateId)
        adoption(templateId, row = Adoption(status = "APPROVED", decidedBy = CHECKER, count = 3))
        adoption(
            templateId,
            row = Adoption(status = "REJECTED", decidedBy = CHECKER, reason = "No."),
        )
        adoption(templateId, row = Adoption(status = "WITHDRAWN", decidedBy = MAKER))

        assertViolates("chk_chart_template_adoption_language") {
            adoption(templateId, row = Adoption(language = "eng"))
        }
        assertViolates("chk_chart_template_adoption_status") {
            adoption(templateId, row = Adoption(status = "OTHER", decidedBy = CHECKER))
        }
        assertViolates("chk_chart_template_adoption_count") {
            adoption(templateId, row = Adoption(status = "APPROVED", decidedBy = CHECKER))
        }
        assertViolates("chk_chart_template_adoption_count") {
            adoption(
                templateId,
                row = Adoption(status = "APPROVED", decidedBy = CHECKER, count = 501),
            )
        }
        assertViolates("chk_chart_template_adoption_count") {
            adoption(templateId, row = Adoption(count = 1))
        }
        assertViolates("chk_chart_template_adoption_decision") {
            adoption(templateId, row = Adoption(status = "APPROVED", count = 1))
        }
        assertViolates("chk_chart_template_adoption_decision") {
            adoption(templateId, row = Adoption(decidedBy = CHECKER))
        }
        assertViolates("chk_chart_template_adoption_second_actor") {
            adoption(templateId, row = Adoption(status = "APPROVED", decidedBy = MAKER, count = 1))
        }
        assertViolates("chk_chart_template_adoption_withdrawal") {
            adoption(templateId, row = Adoption(status = "WITHDRAWN", decidedBy = CHECKER))
        }
        assertViolates("chk_chart_template_adoption_reason") {
            adoption(templateId, row = Adoption(status = "REJECTED", decidedBy = CHECKER))
        }
    }

    @Test
    fun `a tenant holds one open adoption, and a rejected or withdrawn one frees it`() {
        val templateId = template()
        val organisationId = organisation()
        adoption(
            templateId,
            organisationId,
            Adoption(status = "REJECTED", decidedBy = CHECKER, reason = "No."),
        )
        adoption(templateId, organisationId, Adoption(status = "WITHDRAWN", decidedBy = MAKER))
        adoption(templateId, organisationId)

        assertViolates("uq_chart_template_adoption_open") {
            adoption(templateId, organisationId)
        }
        assertViolates("uq_chart_template_adoption_open") {
            adoption(
                templateId,
                organisationId,
                Adoption(status = "APPROVED", decidedBy = CHECKER, count = 1),
            )
        }
    }

    @Test
    fun `the application role reads templates and writes only the decision of an adoption`() {
        val templateId = template()
        account(templateId, "1000")
        val organisationId = organisation()
        val adoptionId = adoption(templateId, organisationId)
        dsl.execute(
            "INSERT INTO public.chart_template_adoption_transition_log " +
                "(organisation_id, entity_id, transition_name, status_from, status_to, " +
                "created_at, updated_at) VALUES (?, ?, 'APPROVE', 'PENDING_APPROVAL', " +
                "'APPROVED', now(), now())",
            organisationId,
            adoptionId,
        )
        dsl.fetch("SELECT * FROM public.chart_template_account")

        listOf("chart_template", "chart_template_account").forEach { table ->
            assertPrivilegeRefused("updating $table") {
                dsl.execute("UPDATE public.$table SET row_version = 1")
            }
            assertPrivilegeRefused("deleting from $table") {
                dsl.execute("DELETE FROM public.$table")
            }
        }
        assertPrivilegeRefused("inserting a template") {
            dsl.execute("INSERT INTO public.chart_template DEFAULT VALUES")
        }
        listOf("chart_template_id = '$templateId'", "created_by = '$CHECKER'").forEach {
            assertPrivilegeRefused("updating $it on an adoption") {
                dsl.execute("UPDATE public.chart_template_adoption SET $it")
            }
        }
        assertPrivilegeRefused("deleting an adoption") {
            dsl.execute("DELETE FROM public.chart_template_adoption")
        }
        assertPrivilegeRefused("updating a log row") {
            dsl.execute("UPDATE public.chart_template_adoption_transition_log SET reason = 'x'")
        }
        dsl.execute(
            "UPDATE public.chart_template_adoption SET status = 'REJECTED', " +
                "status_reason = 'No.', decided_by = ?, decided_at = now() WHERE id = ?",
            CHECKER,
            adoptionId,
        )
    }

    private fun organisation(): UUID =
        fixture.createOrganisation("chart-template").also(organisations::add)

    private fun template(
        code: String = "T" + uuidV7().toString().takeLast(SUFFIX).uppercase(),
        version: Int = 1,
        name: String = "Template",
        status: String = "ACTIVE",
    ): UUID {
        val id = uuidV7()
        owner.execute(
            "INSERT INTO public.chart_template (id, pack_id, code, version_number, name, " +
                "status, effective_from, created_at, updated_at) VALUES (?, " +
                "(SELECT id FROM public.regulatory_pack WHERE pack_code = 'KE-SASRA-NWDT'), " +
                "?, ?, ?, ?, DATE '2026-01-01', now(), now())",
            id,
            code,
            version,
            name,
            status,
        )
        templates += id
        return id
    }

    private fun account(
        templateId: UUID,
        code: String,
        row: Account = Account(),
    ) {
        owner.execute(
            "INSERT INTO public.chart_template_account (chart_template_id, account_code, " +
                "parent_code, account_class, account_usage, is_contra_account, " +
                "manual_posting_allowed, is_monetary, balance_watch, names, classifications, " +
                "sort_order, created_at, updated_at) VALUES (?, ?, ?, ?, ?, false, true, " +
                "true, ?, ?::jsonb, ?::jsonb, 1, now(), now())",
            templateId,
            code,
            row.parent,
            row.accountClass,
            row.usage,
            row.watch,
            row.names,
            row.classifications,
        )
    }

    private fun adoption(
        templateId: UUID,
        organisationId: UUID = organisation(),
        row: Adoption = Adoption(),
    ): UUID {
        val id = uuidV7()
        dsl.execute(
            "INSERT INTO public.chart_template_adoption (id, organisation_id, " +
                "chart_template_id, language_code, account_count, status, status_reason, " +
                "submitted_by, submitted_at, decided_by, decided_at, created_at, created_by, " +
                "updated_at) VALUES (?, ?, ?, ?, ?::integer, ?, ?, ?, now(), ?::uuid, " +
                "CASE WHEN ?::uuid IS NULL THEN NULL ELSE now() END, now(), ?, now())",
            id,
            organisationId,
            templateId,
            row.language,
            row.count,
            row.status,
            row.reason,
            MAKER,
            row.decidedBy,
            row.decidedBy,
            MAKER,
        )
        return id
    }

    private data class Account(
        val parent: String? = null,
        val accountClass: String = "ASSET",
        val usage: String = "POSTABLE",
        val watch: String? = null,
        val names: String = """{"en":"Cash"}""",
        val classifications: String = "{}",
    )

    private data class Adoption(
        val status: String = "PENDING_APPROVAL",
        val decidedBy: UUID? = null,
        val count: Int? = null,
        val reason: String? = null,
        val language: String = "en",
    )

    private companion object {
        const val SUFFIX = 12
        val MAKER: UUID = UUID.fromString("00000000-0000-0000-0000-000000000701")
        val CHECKER: UUID = UUID.fromString("00000000-0000-0000-0000-000000000702")
    }
}
