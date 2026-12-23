package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * `V69` (#518, ADR 0061): the account-mapping set, its mapping rows and its log refuse the rows
 * their CHECKs and keys exist to refuse, by name, and the application role keeps exactly the
 * privileges the migration grants. The leg CHECKs are exercised here too: a `ROLE` leg names a
 * role and no account, a `FIXED_ACCOUNT` leg an account and no role, and a rounding leg is never
 * a `ROLE` leg. Inserted through the application's own connection, so each refusal is the
 * constraint's and not a privilege's.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountMappingSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a set's code, name, description and status are shaped by their checks`() {
        val organisationId = fixture.createTenant("mapping-shape").organisationId

        set(organisationId, code = "SACCO_STANDARD")
        set(organisationId, code = "A.B-1")
        assertViolates("chk_gl_account_mapping_set_code") {
            set(organisationId, code = "lower")
        }
        assertViolates("chk_gl_account_mapping_set_code") {
            set(organisationId, code = "")
        }
        assertViolates("chk_gl_account_mapping_set_name") {
            set(organisationId, name = "   ")
        }
        assertViolates("chk_gl_account_mapping_set_description") {
            set(organisationId, description = "x".repeat(1001))
        }
        assertViolates("chk_gl_account_mapping_set_status") {
            set(organisationId, status = "OTHER")
        }
        assertViolates("chk_gl_account_mapping_set_version") {
            set(organisationId, rowVersion = -1)
        }
    }

    @Test
    fun `a decision, a submission and a retirement are recorded whole and by someone else`() {
        val organisationId = fixture.createTenant("mapping-decision").organisationId

        set(organisationId, status = "PENDING_APPROVAL", submittedBy = SUBMITTER)
        set(organisationId, status = "APPROVED", submittedBy = SUBMITTER, decidedBy = CHECKER)
        set(
            organisationId,
            status = "RETIRED",
            submittedBy = SUBMITTER,
            decidedBy = CHECKER,
            retiredBy = CHECKER,
        )
        set(organisationId, status = "CANCELLED")

        assertViolates("chk_gl_account_mapping_set_submission") {
            set(organisationId, status = "PENDING_APPROVAL")
        }
        assertViolates("chk_gl_account_mapping_set_submission") {
            set(organisationId, status = "DRAFT", submittedBy = SUBMITTER)
        }
        assertViolates("chk_gl_account_mapping_set_decision") {
            set(organisationId, status = "APPROVED", submittedBy = SUBMITTER)
        }
        assertViolates("chk_gl_account_mapping_set_decision") {
            set(
                organisationId,
                status = "PENDING_APPROVAL",
                submittedBy = SUBMITTER,
                decidedBy = CHECKER,
            )
        }
        assertViolates("chk_gl_account_mapping_set_second_actor") {
            set(organisationId, status = "APPROVED", submittedBy = SUBMITTER, decidedBy = MAKER)
        }
        assertViolates("chk_gl_account_mapping_set_second_actor") {
            set(organisationId, status = "APPROVED", submittedBy = SUBMITTER, decidedBy = SUBMITTER)
        }
        assertViolates("chk_gl_account_mapping_set_retirement") {
            set(organisationId, status = "RETIRED", submittedBy = SUBMITTER, decidedBy = CHECKER)
        }
        assertViolates("chk_gl_account_mapping_set_reason") {
            set(organisationId, status = "CANCELLED", reason = "   ")
        }
    }

    @Test
    fun `a role is mapped once per set and to an account of the same tenant`() {
        val tenant = fixture.createTenant("mapping-rows")
        val organisationId = tenant.organisationId
        val setId = set(organisationId)

        mapping(organisationId, setId, "CASH", tenant.debitAccountId)
        assertViolates("uq_gl_account_mapping_set_role") {
            mapping(organisationId, setId, "CASH", tenant.creditAccountId)
        }
        assertViolates("chk_gl_account_mapping_role") {
            mapping(organisationId, setId, "cash", tenant.creditAccountId)
        }

        val other = fixture.createTenant("mapping-foreign")
        assertViolates("fk_gl_account_mapping_account") {
            mapping(organisationId, setId, "SETTLEMENT", other.debitAccountId)
        }
        val otherSet = set(other.organisationId)
        assertViolates("fk_gl_account_mapping_set") {
            mapping(organisationId, otherSet, "SETTLEMENT", tenant.creditAccountId)
        }
    }

    @Test
    fun `a live set's code is unique and a cancelled set frees its code`() {
        val organisationId = fixture.createTenant("mapping-code").organisationId

        set(organisationId, code = "DUP", status = "CANCELLED")
        set(organisationId, code = "DUP")
        assertViolates("uq_gl_account_mapping_set_code") { set(organisationId, code = "DUP") }
        assertViolates("uq_gl_account_mapping_set_code") {
            set(
                organisationId,
                code = "DUP",
                status = "APPROVED",
                submittedBy = SUBMITTER,
                decidedBy = CHECKER,
            )
        }
    }

    @Test
    fun `a ROLE leg names a role and no account`() {
        val tenant = fixture.createTenant("mapping-role-leg")
        val organisationId = tenant.organisationId

        leg(
            organisationId,
            postingRuleVersion(organisationId),
            1,
            "ROLE",
            accountId = null,
            role = "SETTLEMENT",
        )
        assertViolates("chk_posting_rule_leg_resolution") {
            leg(
                organisationId,
                postingRuleVersion(organisationId),
                1,
                "ROLE",
                accountId = tenant.debitAccountId,
                role = "CASH",
            )
        }
        assertViolates("chk_posting_rule_leg_resolution") {
            leg(
                organisationId,
                postingRuleVersion(organisationId),
                1,
                "ROLE",
                accountId = null,
                role = null,
            )
        }
        assertViolates("chk_posting_rule_leg_role") {
            leg(
                organisationId,
                postingRuleVersion(organisationId),
                1,
                "ROLE",
                accountId = null,
                role = "cash",
            )
        }
    }

    @Test
    fun `a FIXED leg names an account and no role, and a rounding leg is never a role leg`() {
        val tenant = fixture.createTenant("mapping-fixed-leg")
        val organisationId = tenant.organisationId

        leg(
            organisationId,
            postingRuleVersion(organisationId),
            1,
            "FIXED_ACCOUNT",
            accountId = tenant.creditAccountId,
            role = null,
        )
        assertViolates("chk_posting_rule_leg_resolution") {
            leg(
                organisationId,
                postingRuleVersion(organisationId),
                1,
                "FIXED_ACCOUNT",
                accountId = tenant.debitAccountId,
                role = "CASH",
            )
        }
        assertViolates("chk_posting_rule_leg_resolution") {
            leg(
                organisationId,
                postingRuleVersion(organisationId),
                1,
                "ROLE",
                accountId = null,
                role = "CASH",
                isRounding = true,
            )
        }
    }

    @Test
    fun `the application role writes the set's lifecycle columns and nothing it may not`() {
        val tenant = fixture.createTenant("mapping-privileges")
        val organisationId = tenant.organisationId
        val setId = set(organisationId)
        val mappingId = mapping(organisationId, setId, "CASH", tenant.debitAccountId)
        val requestId = fixture.insertPostingRequest(organisationId)

        listOf("code = 'RENAMED'", "created_by = '$CHECKER'", "created_at = now()")
            .forEach { assignment ->
                assertPrivilegeRefused("updating $assignment on a set") {
                    dsl.execute(
                        "UPDATE public.gl_account_mapping_set SET $assignment WHERE id = ?",
                        setId,
                    )
                }
            }
        assertPrivilegeRefused("deleting a set") {
            dsl.execute("DELETE FROM public.gl_account_mapping_set WHERE id = ?", setId)
        }
        assertPrivilegeRefused("updating a mapping's account") {
            dsl.execute(
                "UPDATE public.gl_account_mapping SET gl_account_id = ? WHERE id = ?",
                tenant.creditAccountId,
                mappingId,
            )
        }
        assertPrivilegeRefused("updating a transition log row") {
            dsl.execute(
                "UPDATE public.gl_account_mapping_set_transition_log SET status_to = 'X' " +
                    "WHERE entity_id = ?",
                setId,
            )
        }
        assertPrivilegeRefused("updating a posting request's mapping set") {
            dsl.execute(
                "UPDATE public.posting_request SET gl_account_mapping_set_id = ? WHERE id = ?",
                setId,
                requestId,
            )
        }

        dsl.execute(
            "UPDATE public.gl_account_mapping_set SET status = 'CANCELLED', updated_at = now(), " +
                "row_version = row_version + 1 WHERE id = ?",
            setId,
        )
        dsl.execute("DELETE FROM public.gl_account_mapping WHERE id = ?", mappingId)
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun set(
        organisationId: UUID,
        code: String = "CODE-${UUID.randomUUID().toString().take(8).uppercase()}",
        name: String = "Standard mapping",
        description: String? = null,
        status: String = "DRAFT",
        submittedBy: UUID? = null,
        decidedBy: UUID? = null,
        retiredBy: UUID? = null,
        reason: String? = null,
        rowVersion: Long = 0,
    ): UUID {
        val now = OffsetDateTime.now()
        val submittedAt = if (submittedBy == null) null else now
        val decidedAt = if (decidedBy == null) null else now
        val retiredAt = if (retiredBy == null) null else now
        return checkNotNull(
            dsl
                .resultQuery(
                    "INSERT INTO public.gl_account_mapping_set (organisation_id, code, name, " +
                        "description, status, status_reason, submitted_by, submitted_at, " +
                        "decided_by, decided_at, retired_by, retired_at, created_at, created_by, " +
                        "updated_at, updated_by, row_version) VALUES (?, ?, ?, ?, ?, ?, ?, " +
                        "?::timestamptz, ?, ?::timestamptz, ?, ?::timestamptz, ?::timestamptz, " +
                        "?, ?::timestamptz, ?, ?) RETURNING id",
                    organisationId,
                    code,
                    name,
                    description,
                    status,
                    reason,
                    submittedBy,
                    submittedAt,
                    decidedBy,
                    decidedAt,
                    retiredBy,
                    retiredAt,
                    now,
                    MAKER,
                    now,
                    MAKER,
                    rowVersion,
                ).fetchOne(0, UUID::class.java),
        )
    }

    private fun mapping(
        organisationId: UUID,
        setId: UUID,
        role: String,
        accountId: UUID,
    ): UUID {
        val now = OffsetDateTime.now()
        return checkNotNull(
            dsl
                .resultQuery(
                    "INSERT INTO public.gl_account_mapping (organisation_id, mapping_set_id, " +
                        "account_role, gl_account_id, created_at, created_by, updated_at, " +
                        "updated_by) VALUES (?, ?, ?, ?, ?::timestamptz, ?, ?::timestamptz, ?) " +
                        "RETURNING id",
                    organisationId,
                    setId,
                    role,
                    accountId,
                    now,
                    MAKER,
                    now,
                    MAKER,
                ).fetchOne(0, UUID::class.java),
        )
    }

    private fun postingRuleVersion(organisationId: UUID): UUID {
        val now = OffsetDateTime.now()
        val ruleId =
            checkNotNull(
                dsl
                    .resultQuery(
                        "INSERT INTO public.posting_rule (organisation_id, rule_code, rule_name, " +
                            "event_code, created_at, updated_at) VALUES (?, ?, 'Rule', ?, " +
                            "?::timestamptz, ?::timestamptz) RETURNING id",
                        organisationId,
                        "RULE-${UUID.randomUUID().toString().take(8).uppercase()}",
                        "EVENT_${UUID.randomUUID().toString().take(8).uppercase()}",
                        now,
                        now,
                    ).fetchOne(0, UUID::class.java),
            )
        return checkNotNull(
            dsl
                .resultQuery(
                    "INSERT INTO public.posting_rule_version (organisation_id, posting_rule_id, " +
                        "version_number, status, effective_from, created_at, updated_at) " +
                        "VALUES (?, ?, 1, 'DRAFT', ?, ?::timestamptz, ?::timestamptz) RETURNING id",
                    organisationId,
                    ruleId,
                    LocalDate.of(2026, 8, 1),
                    now,
                    now,
                ).fetchOne(0, UUID::class.java),
        )
    }

    @Suppress("LongParameterList") // Test helper; named arguments keep call sites readable.
    private fun leg(
        organisationId: UUID,
        versionId: UUID,
        legNumber: Int,
        resolution: String,
        accountId: UUID?,
        role: String?,
        isRounding: Boolean = false,
    ) {
        dsl.execute(
            "INSERT INTO public.posting_rule_leg (organisation_id, posting_rule_version_id, " +
                "leg_number, direction, account_resolution, gl_account_id, account_role, " +
                "amount_source, amount_percentage, is_residual, is_rounding, created_at, " +
                "updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 100, FALSE, ?, now(), now())",
            organisationId,
            versionId,
            legNumber,
            if (isRounding) null else "DEBIT",
            resolution,
            accountId,
            role,
            if (isRounding) null else "FEE",
            isRounding,
        )
    }

    private companion object {
        val MAKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
        val SUBMITTER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a2")
        val CHECKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000b2")
    }
}
