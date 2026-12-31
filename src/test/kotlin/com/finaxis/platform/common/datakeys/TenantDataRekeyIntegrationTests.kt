package com.finaxis.platform.common.datakeys

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.datakeys.adapter.outbound.jobrunr.TenantDataRekeyFailedException
import com.finaxis.platform.common.datakeys.adapter.outbound.jobrunr.TenantDataRekeyJobRequest
import com.finaxis.platform.common.datakeys.adapter.outbound.jobrunr.TenantDataRekeyJobRequestHandler
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.deterministicJobId
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.member.MemberSchemaFixture
import com.finaxis.platform.member.adapter.outbound.persistence.MemberEmploymentCiphertextSource
import com.finaxis.platform.member.adapter.outbound.persistence.MemberIdentifierCiphertextSource
import com.finaxis.platform.member.application.MemberRelatedPartyStore
import com.finaxis.platform.member.application.change.MemberChangePayload
import com.finaxis.platform.member.application.change.MemberRevisionDecision
import com.finaxis.platform.member.application.change.MemberRevisionStore
import com.finaxis.platform.member.application.change.NewMemberRevision
import com.finaxis.platform.member.application.change.SectionChange
import com.finaxis.platform.member.domain.ChangeSection
import com.finaxis.platform.member.domain.IdentificationType
import com.finaxis.platform.member.domain.MemberRevisionStatus
import com.finaxis.platform.member.domain.RelatedParty
import com.finaxis.platform.member.domain.RelationKind
import org.jobrunr.storage.JobNotFoundException
import org.jobrunr.storage.StorageProvider
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The re-key of a tenant's ciphertext after a rotation (#505, ADR 0060 W6 step 5): every envelope,
 * history rows included, moves to the active version with its plaintext unchanged; the re-key is
 * idempotent; the job is requested in its rotation's transaction, under a deterministic id, and
 * opens the tenant's own scope; and a completed run is audited with ids and counts only.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class TenantDataRekeyIntegrationTests(
    private val dsl: DSLContext,
    private val keys: TenantDataKeyService,
    private val rekey: TenantDataRekeyService,
    private val handler: TenantDataRekeyJobRequestHandler,
    private val settings: OrganisationSettingsStore,
    private val storage: StorageProvider,
    private val index: TenantBlindIndex,
    private val cipher: TenantDataCipher,
    private val relatedParties: MemberRelatedPartyStore,
    private val revisions: MemberRevisionStore,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val transaction = TransactionTemplate(transactionManager)
    private val person: UUID = insertPerson(dsl)

    private fun tenantWithKey(label: String): UUID =
        fixture.createOrganisation(label).also { keys.createInitialKey(it, SystemActor.ID) }

    private fun write(
        organisation: UUID,
        key: String,
        value: String,
    ) {
        transaction.executeWithoutResult {
            TenantDataScope.within(organisation) {
                settings.upsertSetting(organisation, key, value, "STRING", true, SystemActor.ID)
            }
        }
    }

    private fun currentValue(
        organisation: UUID,
        key: String,
    ): String? =
        TenantDataScope.within(organisation) {
            settings.currentSetting(organisation, key)?.value
        }

    /** Every stored row of the tenant, history included, as its key and its raw JSON value. */
    private fun rawRows(organisation: UUID): List<Pair<String, String>> =
        dsl
            .select(ORGANISATION_SETTING.SETTING_KEY, ORGANISATION_SETTING.SETTING_VALUE)
            .from(ORGANISATION_SETTING)
            .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(organisation))
            .orderBy(ORGANISATION_SETTING.ID)
            .fetch()
            .map { row ->
                requireNotNull(row.value1()) to requireNotNull(row.value2()).data()
            }

    @Test
    fun `rekeying moves every ciphertext, history included, without changing its plaintext`() {
        val org = tenantWithKey("rekey-history")
        write(org, "test_secret", "v-one")
        write(org, "test_secret", "v-two")
        write(org, "test_other", "v-three")
        keys.rotate(org, person, "rotate")

        val result = rekey.rekey(org)

        assertEquals(2, result.keyVersion)
        assertEquals(
            mapOf(
                "organisation_setting" to 3,
                "member_person" to 0,
                "stored_object" to 0,
                "tenant_blind_index_key" to 0,
                "member_identifier" to 0,
                "member_related_party" to 0,
                "member_employment" to 0,
                "member_revision" to 0,
                "settlement_account" to 0,
                "statement_line" to 0,
                "member_payout_account" to 0,
                "payout_instruction" to 0,
                "receipt" to 0,
                "cheque" to 0,
                "checkoff_remittance_line" to 0,
                "deposit_account" to 0,
                "loan_application" to 0,
            ),
            result.reencrypted,
        )
        assertEquals(0L, result.remaining)
        assertEquals(mapOf(2 to 3L), keys.ciphertextCounts(org))
        assertEquals("v-two", currentValue(org, "test_secret"))
        keys.destroy(org, 1, person, "re-keyed")
        assertEquals("v-three", currentValue(org, "test_other"))
    }

    @Test
    fun `rekeying re-seals the index key and identifier values and changes no index`() {
        val org = tenantWithKey("rekey-identifiers")
        val members = MemberSchemaFixture(dsl)
        val member = members.member(org, members.branch(org))
        val id = uuidV7()
        val context = MemberIdentifierCiphertextSource.valueContext(id)
        val before =
            transaction.execute {
                TenantDataScope.within(org) {
                    val mac = index.mac(org, "member_identifier.national_id", "AB1234")
                    val envelope = cipher.encryptText(org, context, "AB1234")
                    members.identifier(
                        org,
                        member,
                        MemberSchemaFixture.Identifier(index = mac, envelope = envelope),
                        id,
                    )
                    mac
                }
            }
        keys.rotate(org, person, "rotate")

        val result = rekey.rekey(org)

        assertEquals(1, result.reencrypted["tenant_blind_index_key"])
        assertEquals(1, result.reencrypted["member_identifier"])
        assertEquals(0L, result.remaining)
        keys.destroy(org, 1, person, "re-keyed")
        TenantDataScope.within(org) {
            assertContentEquals(
                before,
                index.macIfKeyed(org, "member_identifier.national_id", "AB1234"),
            )
            val envelope =
                dsl.fetchValue(MEMBER_IDENTIFIER.VALUE_ENC, MEMBER_IDENTIFIER.ID.eq(id))
            assertEquals("AB1234", cipher.decryptText(org, context, requireNotNull(envelope)))
        }
    }

    @Test
    fun `rekeying re-seals every related-party envelope, one row at a time`() {
        val org = tenantWithKey("rekey-parties")
        val members = MemberSchemaFixture(dsl)
        val member = members.member(org, members.branch(org))
        val stored =
            transaction.execute {
                TenantDataScope.within(org) {
                    relatedParties.insert(
                        org,
                        member,
                        RelatedParty(
                            kind = RelationKind.NOMINEE,
                            fullName = "Amani",
                            relationship = "Child",
                            contact = "0712000111",
                            allocationPercent = BigDecimal("100.00"),
                            dateOfBirth = LocalDate.parse("2015-01-01"),
                            guardianName = "Juma",
                            guardianContact = "0712000222",
                            identificationType = IdentificationType.BIRTH_CERTIFICATE,
                            identificationNumber = "12345/2015",
                        ),
                        person,
                    )
                }
            }
        keys.rotate(org, person, "rotate")

        val result = rekey.rekey(org)

        assertEquals(4, result.reencrypted["member_related_party"])
        assertEquals(0L, result.remaining)
        keys.destroy(org, 1, person, "re-keyed")
        TenantDataScope.within(org) {
            val party = relatedParties.current(org, member).single()
            assertEquals(stored, party.id)
            assertEquals("0712000111", party.party.contact)
            assertEquals("0712000222", party.party.guardianContact)
            assertEquals("12345/2015", party.party.identificationNumber)
            assertEquals(LocalDate.parse("2015-01-01"), party.party.dateOfBirth)
        }
    }

    @Test
    fun `rekeying re-seals payroll numbers and leaves their blind index`() {
        val org = tenantWithKey("rekey-payroll")
        val members = MemberSchemaFixture(dsl)
        val member = members.member(org, members.branch(org))
        val employer = plantEmployer(org)
        val id = uuidV7()
        val context = MemberEmploymentCiphertextSource.payrollContext(id)
        val before =
            transaction.execute {
                TenantDataScope.within(org) {
                    val mac = index.mac(org, "member_employment.payroll", "PAY1")
                    val now = OffsetDateTime.now()
                    dsl
                        .insertInto(MEMBER_EMPLOYMENT)
                        .set(MEMBER_EMPLOYMENT.ID, id)
                        .set(MEMBER_EMPLOYMENT.ORGANISATION_ID, org)
                        .set(MEMBER_EMPLOYMENT.MEMBER_ID, member)
                        .set(MEMBER_EMPLOYMENT.EMPLOYER_ID, employer)
                        .set(
                            MEMBER_EMPLOYMENT.PAYROLL_NUMBER_ENC,
                            cipher.encryptText(org, context, "PAY1"),
                        ).set(MEMBER_EMPLOYMENT.PAYROLL_BLIND_INDEX, mac)
                        .set(MEMBER_EMPLOYMENT.FROM_DATE, LocalDate.of(2020, 1, 1))
                        .set(MEMBER_EMPLOYMENT.CREATED_AT, now)
                        .set(MEMBER_EMPLOYMENT.UPDATED_AT, now)
                        .execute()
                    mac
                }
            }
        keys.rotate(org, person, "rotate")

        val result = rekey.rekey(org)

        assertEquals(1, result.reencrypted["member_employment"])
        assertEquals(0L, result.remaining)
        keys.destroy(org, 1, person, "re-keyed")
        TenantDataScope.within(org) {
            val row = dsl.fetchSingle(MEMBER_EMPLOYMENT, MEMBER_EMPLOYMENT.ID.eq(id))
            assertContentEquals(before, row.payrollBlindIndex)
            assertEquals(
                "PAY1",
                cipher.decryptText(org, context, requireNotNull(row.payrollNumberEnc)),
            )
        }
    }

    @Test
    fun `rekeying re-seals the values of a member change, decided ones included`() {
        val org = tenantWithKey("rekey-changes")
        val members = MemberSchemaFixture(dsl)
        val member = members.member(org, members.branch(org))
        val id = uuidV7()
        val payload = MemberChangePayload(language = SectionChange("en", "sw"))
        transaction.executeWithoutResult {
            TenantDataScope.within(org) {
                val revision =
                    revisions.insert(
                        NewMemberRevision(
                            id = id,
                            organisationId = org,
                            memberId = member,
                            sections = listOf(ChangeSection.LANGUAGE),
                            baseRowVersion = 0,
                            proposedBy = person,
                            payload = payload,
                        ),
                    )
                revisions.decide(
                    revision,
                    MemberRevisionDecision(MemberRevisionStatus.WITHDRAWN, person),
                )
            }
        }
        keys.rotate(org, person, "rotate")

        val result = rekey.rekey(org)

        assertEquals(1, result.reencrypted["member_revision"])
        assertEquals(0L, result.remaining)
        keys.destroy(org, 1, person, "re-keyed")
        TenantDataScope.within(org) {
            assertEquals(payload, revisions.payload(org, id))
        }
    }

    private fun plantEmployer(org: UUID): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(EMPLOYER)
            .set(EMPLOYER.ID, id)
            .set(EMPLOYER.ORGANISATION_ID, org)
            .set(EMPLOYER.CODE, "E-1")
            .set(EMPLOYER.NAME, "Mlima")
            .set(EMPLOYER.STATUS, "ACTIVE")
            .set(EMPLOYER.PROPOSED_BY, person)
            .set(EMPLOYER.DECIDED_BY, uuidV7())
            .set(EMPLOYER.DECIDED_AT, now)
            .set(EMPLOYER.CREATED_AT, now)
            .set(EMPLOYER.UPDATED_AT, now)
            .execute()
        return id
    }

    @Test
    fun `rekeying twice moves nothing the second time`() {
        val org = tenantWithKey("rekey-twice")
        write(org, "test_secret", "again")
        keys.rotate(org, person, "rotate")
        rekey.rekey(org)

        val second = rekey.rekey(org)

        assertEquals(
            mapOf(
                "organisation_setting" to 0,
                "member_person" to 0,
                "stored_object" to 0,
                "tenant_blind_index_key" to 0,
                "member_identifier" to 0,
                "member_related_party" to 0,
                "member_employment" to 0,
                "member_revision" to 0,
                "settlement_account" to 0,
                "statement_line" to 0,
                "member_payout_account" to 0,
                "payout_instruction" to 0,
                "receipt" to 0,
                "cheque" to 0,
                "checkoff_remittance_line" to 0,
                "deposit_account" to 0,
                "loan_application" to 0,
            ),
            second.reencrypted,
        )
        assertEquals(0L, second.remaining)
    }

    @Test
    fun `a re-key leaves other tenants alone`() {
        val org = tenantWithKey("rekey-owner")
        val other = tenantWithKey("rekey-bystander")
        write(other, "test_secret", "theirs")
        val before = rawRows(other)
        write(org, "test_secret", "ours")
        keys.rotate(org, person, "rotate")

        rekey.rekey(org)

        assertEquals(before, rawRows(other))
        assertEquals(mapOf(1 to 1L), keys.ciphertextCounts(other))
    }

    /** The poller is still in this context; `DataKeyOutboxHandlersTests` covers the job queued. */
    @Test
    fun `rotation stores one event for the re-key handler with its commit`() {
        val org = tenantWithKey("rekey-enqueue")

        keys.rotate(org, person, "rotate")

        val payload =
            dsl
                .fetch(
                    "SELECT payload FROM outbox_record WHERE handler_id = ? AND payload LIKE ?",
                    "data-keys.rekey-tenant",
                    "%$org%",
                ).single()
                .get(0, String::class.java)
        assertTrue(payload.contains("\"keyVersion\":2"), payload)
    }

    @Test
    fun `a rolled-back rotation enqueues no re-key`() {
        val org = tenantWithKey("rekey-rollback")

        transaction.executeWithoutResult {
            keys.rotate(org, person, "rotate")
            it.setRollbackOnly()
        }

        val waiting = "SELECT 1 FROM outbox_record WHERE payload::text LIKE ?"
        assertEquals(0, dsl.fetch(waiting, "%$org%").size)
        assertFailsWith<JobNotFoundException> {
            storage.getJobById(deterministicJobId("tenant-data-rekey:$org:2"))
        }
    }

    @Test
    fun `the re-key job opens the tenant's data scope`() {
        val org = tenantWithKey("rekey-job")
        write(org, "test_secret", "job-moved")
        keys.rotate(org, person, "rotate")

        handler.run(TenantDataRekeyJobRequest(org))

        assertEquals(mapOf(2 to 1L), keys.ciphertextCounts(org))
        assertEquals("job-moved", currentValue(org, "test_secret"))
        assertNull(TenantDataScope.current(), "the job leaves no scope open")
    }

    @Test
    fun `a re-key that finds a value which is not an envelope fails without moving anything`() {
        val org = tenantWithKey("rekey-poison-shape")
        plantSensitiveSetting(dsl, org, "test_poison", "not-an-envelope")
        keys.rotate(org, person, "rotate")

        assertSanitisedFailure(
            org,
            MalformedTenantCiphertextException::class.java.name,
            "not-an-envelope",
        )
    }

    @Test
    fun `a re-key that finds an envelope with a corrupt tag fails without moving anything`() {
        val org = tenantWithKey("rekey-poison-tag")
        val corrupt =
            "${TenantCiphertext.PREFIX}.1." +
                Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(40) { 7 })
        plantSensitiveSetting(dsl, org, "test_poison", corrupt)
        keys.rotate(org, person, "rotate")

        assertSanitisedFailure(
            org,
            TenantDataDecryptionException::class.java.name,
            corrupt,
        )
    }

    /**
     * The job's failure is the exception's class name and nothing else: no cause, no message text,
     * no stored value. The rejected batch rolls back, so the stored values are unchanged, and the
     * run writes no completion audit row. Returning at all is the proof that it does not loop.
     */
    private fun assertSanitisedFailure(
        org: UUID,
        expectedClass: String,
        plantedText: String,
    ) {
        val before = rawRows(org)
        val failure =
            assertFailsWith<TenantDataRekeyFailedException> {
                handler.run(TenantDataRekeyJobRequest(org))
            }
        assertEquals(expectedClass, failure.message)
        assertNull(failure.cause)
        assertFalse(plantedText in failure.message.orEmpty())
        assertEquals(before, rawRows(org), "the failed re-key moved nothing")
        assertEquals(
            0,
            dsl
                .fetch(
                    "SELECT 1 FROM audit_event WHERE organisation_id = ? AND action = ?",
                    org,
                    TenantDataKeyAuditActions.REKEY,
                ).size,
            "a failed re-key writes no completion audit row",
        )
        assertNull(TenantDataScope.current(), "the failed job leaves no scope open")
    }

    @Test
    fun `a completed re-key is audited with counts only`() {
        val org = tenantWithKey("rekey-audit")
        write(org, "test_secret", "audited")
        keys.rotate(org, person, "rotate")

        rekey.rekey(org)

        val rows =
            dsl
                .fetch(
                    "SELECT * FROM audit_event WHERE organisation_id = ? AND action = ?",
                    org,
                    TenantDataKeyAuditActions.REKEY,
                ).intoMaps()
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals("SYSTEM", row["actor_type"])
        val metadata = ObjectMapper().readTree(row["metadata_jsonb"].toString())
        assertEquals(
            setOf("keyVersion", "reencrypted", "remaining"),
            metadata.fieldNames().asSequence().toSet(),
        )
        assertEquals(2, metadata["keyVersion"].asInt())
        assertEquals(1, metadata["reencrypted"].asInt())
        assertEquals(0, metadata["remaining"].asInt())
    }
}

/**
 * Plants a current sensitive setting row whose stored JSON is [storedValue] exactly, bypassing the
 * settings store (which would encrypt it). A test uses it to put a value the re-key must refuse
 * under a tenant's key.
 */
internal fun plantSensitiveSetting(
    dsl: DSLContext,
    organisation: UUID,
    key: String,
    storedValue: String,
) {
    val now = OffsetDateTime.now()
    dsl
        .insertInto(ORGANISATION_SETTING)
        .set(ORGANISATION_SETTING.ORGANISATION_ID, organisation)
        .set(ORGANISATION_SETTING.SETTING_KEY, key)
        .set(ORGANISATION_SETTING.SETTING_VALUE, JSONB.jsonb("\"$storedValue\""))
        .set(ORGANISATION_SETTING.VALUE_TYPE, "STRING")
        .set(ORGANISATION_SETTING.IS_SENSITIVE, true)
        .set(ORGANISATION_SETTING.EFFECTIVE_FROM, now)
        .set(ORGANISATION_SETTING.CREATED_AT, now)
        .set(ORGANISATION_SETTING.CREATED_BY, SystemActor.ID)
        .set(ORGANISATION_SETTING.UPDATED_AT, now)
        .set(ORGANISATION_SETTING.UPDATED_BY, SystemActor.ID)
        .execute()
}
