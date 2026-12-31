package com.finaxis.platform.segregation

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.architecture.ProductionClasses
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.TenantDataContextException
import com.finaxis.platform.common.datakeys.TenantDataDecryptionException
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.jooq.tables.references.MEMBER_PERSON
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.lifecycle.adapter.outbound.persistence.OrganisationSettingCiphertextSource
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.segregation.engine.Exchange
import com.finaxis.platform.segregation.engine.ProbeCall
import com.finaxis.platform.segregation.engine.ProbeSender
import com.finaxis.platform.segregation.engine.ResponseNormaliser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationContext
import org.springframework.http.HttpMethod
import org.springframework.test.web.servlet.MockMvc
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The tenant data keys are unusable across tenants (#514, decision O): the classes that use the
 * cipher are a pinned set, one tenant's envelope and key are refused in another tenant's scope,
 * and another tenant's envelope planted in a setting is never served through the route.
 */
@SegregationTest
class DataKeySegregationTests(
    private val context: ApplicationContext,
    private val database: IsolatedPostgresDatabase,
    private val mockMvc: MockMvc,
    private val apiJsonCodec: ApiJsonCodec,
    private val cipher: TenantDataCipher,
) {
    private val tenants: SegregationTenants by lazy {
        SegregationSeeder(SeedingServices.of(context), database).tenants()
    }

    private val sender: ProbeSender by lazy { ProbeSender(mockMvc, apiJsonCodec.mapper) }

    @Test
    fun `only the pinned classes use the tenant data cipher`() {
        val users =
            ProductionClasses
                .mentioning(TenantDataCipher::class.java)
                .filter { cls ->
                    cls.name != TenantDataCipher::class.java.name &&
                        cls.directDependenciesFromSelf.any {
                            it.targetClass.name == TenantDataCipher::class.java.name
                        }
                }.map { it.name }
                .toSet()

        assertThat(users)
            .describedAs("classes that use TenantDataCipher; a new user needs a probe or a reason")
            .isEqualTo(PINNED_CIPHER_USERS)
    }

    @Test
    fun `a tenant's envelope does not decrypt in another tenant's scope`() {
        val envelope = inScope(tenants.b.organisationId) { encrypt(tenants.b, "b-secret") }

        assertThrows(TenantDataDecryptionException::class.java) {
            inScope(tenants.a.organisationId) {
                cipher.decryptText(tenants.a.organisationId, CONTEXT, envelope)
            }
        }
    }

    @Test
    fun `a tenant's key does not decrypt another tenant's envelope in its own scope`() {
        val envelope = inScope(tenants.b.organisationId) { encrypt(tenants.b, "b-secret") }

        assertThrows(TenantDataContextException::class.java) {
            inScope(tenants.a.organisationId) {
                cipher.decryptText(tenants.b.organisationId, CONTEXT, envelope)
            }
        }
    }

    @Test
    fun `a tenant's key is refused in another tenant's scope`() {
        assertThrows(TenantDataContextException::class.java) {
            inScope(tenants.a.organisationId) { encrypt(tenants.b, "b-secret") }
        }
    }

    @Test
    fun `a tenant's own envelope in its setting is served masked`() {
        val key = unsetKeyOf(tenants.a)
        val plaintext = "own-${tenants.a.marker}"
        val envelope = inScope(tenants.a.organisationId) { encrypt(tenants.a, plaintext, key) }
        val rowId = plantSensitiveSetting(tenants.a, key, envelope)
        try {
            val answer = readSetting(tenants.a, key)

            // The positive control: A's own sensitive value is served (2xx), and masked, never in
            // clear, which is the only form in which the route serves a sensitive setting. The
            // setting must come back as sensitive with the mask in its value (review item 9): a
            // default or empty answer must not pass.
            assertThat(
                answer.status,
            ).describedAs("A's read of its own envelope").isBetween(200, 299)
            assertThat(answer.body)
                .describedAs("A's own sensitive setting is flagged sensitive")
                .contains("\"sensitive\":true")
            assertThat(answer.body)
                .describedAs("A's own sensitive setting is served masked")
                .contains("\"value\":\"$MASK\"")
            assertThat(answer.body)
                .describedAs("A's plaintext in A's own settings answer")
                .doesNotContain(plaintext)
        } finally {
            deleteSetting(rowId)
        }
    }

    @Test
    fun `another tenant's envelope planted in a setting is never served`() {
        val key = unsetKeyOf(tenants.a)
        val plaintext = "transplant-${tenants.b.marker}"
        val envelope = inScope(tenants.b.organisationId) { encrypt(tenants.b, plaintext, key) }
        val rowId = plantSensitiveSetting(tenants.a, key, envelope)
        try {
            val answer = readSetting(tenants.a, key)

            // The specific refusal (review item 11): the envelope is B's, so A's scope cannot
            // decrypt it, and the route answers exactly 409 with the data-key problem code. It
            // names neither B's plaintext, nor B's marker, nor B's organisation id.
            assertThat(answer.status)
                .describedAs("A's read of a planted envelope of B's")
                .isEqualTo(CONFLICT)
            assertThat(sender.problemCode(answer))
                .describedAs("the problem code of A's read of B's envelope")
                .isEqualTo(DATA_KEYS_UNAVAILABLE)
            assertThat(answer.body)
                .describedAs("B's plaintext in A's settings answer")
                .doesNotContain(plaintext)
            assertThat(
                ResponseNormaliser.namesForeignData(
                    answer.body,
                    setOf(tenants.b.marker.lowercase()),
                ),
            ).describedAs("B's marker in A's settings answer")
                .isFalse()
            assertThat(answer.body)
                .describedAs("B's organisation id in A's settings answer")
                .doesNotContainIgnoringCase(tenants.b.organisationId.toString())
        } finally {
            deleteSetting(rowId)
        }
    }

    @Test
    fun `another tenant's date of birth planted on a member is never served`() {
        val mine = checkNotNull(tenants.a.ids[ResourceKind.MEMBER])
        val theirs = checkNotNull(tenants.b.ids[ResourceKind.MEMBER])
        // A's member may hold none: the suite's own-id control amends it.
        val own = dateOfBirthOf(mine)
        plantDateOfBirth(mine, checkNotNull(dateOfBirthOf(theirs)))
        try {
            val answer =
                sender.send(
                    ProbeCall(HttpMethod.GET, "/api/v1/members/$mine", null),
                    tenants.tokenOf(tenants.a, tenantScopeCodes()),
                )

            assertThat(answer.status).isEqualTo(CONFLICT)
            assertThat(sender.problemCode(answer)).isEqualTo(DATA_KEYS_UNAVAILABLE)
            assertThat(answer.body).doesNotContain("1990")
        } finally {
            plantDateOfBirth(mine, own)
        }
    }

    private fun dateOfBirthOf(member: UUID): String? =
        database.ownerDsl
            .select(MEMBER_PERSON.DATE_OF_BIRTH_ENC)
            .from(MEMBER_PERSON)
            .where(MEMBER_PERSON.MEMBER_ID.eq(member))
            .fetchOne(MEMBER_PERSON.DATE_OF_BIRTH_ENC)

    private fun plantDateOfBirth(
        member: UUID,
        envelope: String?,
    ) {
        database.ownerDsl
            .update(MEMBER_PERSON)
            .set(MEMBER_PERSON.DATE_OF_BIRTH_ENC, envelope)
            .where(MEMBER_PERSON.MEMBER_ID.eq(member))
            .execute()
    }

    private fun readSetting(
        tenant: SegregationTenant,
        key: String,
    ): Exchange =
        sender.send(
            ProbeCall(HttpMethod.GET, "/api/v1/tenant/settings/$key", null),
            tenants.tokenOf(tenant, tenantScopeCodes()),
        )

    private fun deleteSetting(rowId: UUID) {
        database.ownerDsl
            .deleteFrom(ORGANISATION_SETTING)
            .where(ORGANISATION_SETTING.ID.eq(rowId))
            .execute()
    }

    private fun encrypt(
        tenant: SegregationTenant,
        plaintext: String,
        key: String? = null,
    ): String =
        cipher.encryptText(
            tenant.organisationId,
            key?.let { OrganisationSettingCiphertextSource.contextOf(it) } ?: CONTEXT,
            plaintext,
        )

    private fun <T> inScope(
        organisationId: UUID,
        block: () -> T,
    ): T = TenantDataScope.within(organisationId, block)

    /** A catalogue key the tenant has no current setting for. */
    private fun unsetKeyOf(tenant: SegregationTenant): String {
        val current =
            database.ownerDsl
                .select(ORGANISATION_SETTING.SETTING_KEY)
                .from(ORGANISATION_SETTING)
                .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(tenant.organisationId))
                .and(ORGANISATION_SETTING.EFFECTIVE_TO.isNull)
                .fetchSet(ORGANISATION_SETTING.SETTING_KEY)
        // No catalogue key is both tenant-readable and sensitive, so the planted envelope sits on
        // the first tenant-readable key the tenant has not set. A platform-only key would answer
        // 403 for the wrong reason, and `base_currency` (a mirror of the organisation's column,
        // which never reads a stored row) or an internal key would answer without the planted row,
        // so each of those would pass vacuously.
        return TenantSettingCatalog.keys().sorted().first {
            it !in current &&
                it != TenantSettingCatalog.BASE_CURRENCY_KEY &&
                it !in TenantSettingCatalog.internalKeys &&
                !TenantSettingCatalog.require(it).platformAdminOnly
        }
    }

    /** Owner-inserts a sensitive current row of [tenant] holding [envelope]; returns its id. */
    private fun plantSensitiveSetting(
        tenant: SegregationTenant,
        key: String,
        envelope: String,
    ): UUID {
        val now = OffsetDateTime.now()
        val id = uuidV7()
        database.ownerDsl
            .insertInto(ORGANISATION_SETTING)
            .set(ORGANISATION_SETTING.ID, id)
            .set(ORGANISATION_SETTING.ORGANISATION_ID, tenant.organisationId)
            .set(ORGANISATION_SETTING.SETTING_KEY, key)
            .set(
                ORGANISATION_SETTING.SETTING_VALUE,
                org.jooq.JSONB.valueOf(apiJsonCodec.mapper.writeValueAsString(envelope)),
            ).set(ORGANISATION_SETTING.VALUE_TYPE, "STRING")
            .set(ORGANISATION_SETTING.IS_SENSITIVE, true)
            .set(ORGANISATION_SETTING.EFFECTIVE_FROM, now)
            .set(ORGANISATION_SETTING.CREATED_AT, now)
            .set(ORGANISATION_SETTING.UPDATED_AT, now)
            .execute()
        return id
    }

    private fun tenantScopeCodes(): Set<String> =
        database.ownerDsl
            .select(com.finaxis.platform.jooq.tables.references.PERMISSION.PERMISSION_CODE)
            .from(com.finaxis.platform.jooq.tables.references.PERMISSION)
            .where(
                com.finaxis.platform.jooq.tables.references.PERMISSION.GRANT_SCOPE
                    .eq("TENANT"),
            ).and(
                com.finaxis.platform.jooq.tables.references.PERMISSION.STATUS
                    .eq("ACTIVE"),
            ).fetchSet(com.finaxis.platform.jooq.tables.references.PERMISSION.PERMISSION_CODE)
            .filterNotNull()
            .toSet()

    private companion object {
        const val CONTEXT = "segregation-probe"
        const val CONFLICT = 409
        const val DATA_KEYS_UNAVAILABLE = "data_keys.unavailable"

        /** The mask a sensitive setting is served with (`TenantSettingsService.MASK`). */
        const val MASK = "***REDACTED***"

        /**
         * The classes that use [TenantDataCipher], each with its reason (decision O (1)). A new
         * user fails the rule until it is pinned here with a reason, and a probe covers its routes.
         */
        val PINNED_CIPHER_USERS: Set<String> =
            setOf(
                // The cipher's own implementation.
                "com.finaxis.platform.common.datakeys.AesGcmTenantDataCipher",
                // The cipher's extension functions (encryptText, decryptText), a file facade.
                "com.finaxis.platform.common.datakeys.TenantDataKeysKt",
                // The sensitive-setting store: encrypts and decrypts the settings route's values.
                "com.finaxis.platform.lifecycle.adapter.outbound.persistence" +
                    ".JooqOrganisationSettingsStore",
                // The ciphertext source of the key rotation: re-encrypts sensitive setting rows.
                "com.finaxis.platform.lifecycle.adapter.outbound.persistence" +
                    ".OrganisationSettingCiphertextSource",
                // The employment store: seals and opens payroll numbers; the seeder writes B's and
                // the employment routes are probed (#540).
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".JooqMemberEmploymentStore",
                // What an employer calls its staff: opens those numbers for the deduction list,
                // whose routes are probed (#575).
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".JooqCheckOffPayroll",
                // The ciphertext source of the key rotation for those envelopes.
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".MemberEmploymentCiphertextSource",
                // The change store: seals and opens a member change's values; the seeder writes
                // B's and the change routes are probed (#545).
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".JooqMemberRevisionStore",
                // The ciphertext source of the key rotation for those envelopes.
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".MemberRevisionCiphertextSource",
                // The member store: seals and opens a date of birth, probed below (#532).
                "com.finaxis.platform.member.adapter.outbound.persistence.JooqMemberStore",
                // The ciphertext source of the key rotation for those envelopes.
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".MemberPersonCiphertextSource",
                // The identifier store: seals and opens identifier values; the seeder writes B's
                // and the identifier routes are probed (#537).
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".JooqMemberIdentifierStore",
                // The settlement account store: seals the society's own account number; the seeder
                // writes B's and its routes, which only show it masked, are probed (#568).
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".JooqSettlementAccountStore",
                // The ciphertext source of the key rotation for those envelopes.
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".SettlementAccountCiphertextSource",
                // The statement store: seals who paid and what they typed on a line; the seeder
                // writes B's lines and the reads that open them are probed (#571).
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".JooqStatementStore",
                // The ciphertext source of the key rotation for those envelopes.
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".StatementLineCiphertextSource",
                // What opens and seals where a payout goes, for the stores of the payouts and of a
                // member's payout accounts; both are seeded and probed (#572).
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".PayoutBeneficiaryCipher",
                // The ciphertext sources of the key rotation for those envelopes.
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".MemberPayoutAccountCiphertextSource",
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".PayoutCiphertextSource",
                // The receipt store: seals who paid; the seeder writes B's receipts and the reads
                // that open them are probed (#573).
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".JooqReceiptStore",
                // The ciphertext source of the key rotation for those envelopes.
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".ReceiptCiphertextSource",
                // The statement matching: opens a line's text to find whom it belongs to, in the
                // job of the line's own tenant; no route reaches it (#579).
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".JooqStatementLineMatches",
                // A cheque a member paid with: seals who drew it, and opens it for the one read.
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".ChequeCiphertextSource",
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".JooqChequeStore",
                // What employers say they deducted (#581): seals a payroll number nobody has.
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".JooqCheckoffRemittanceStore",
                "com.finaxis.platform.payments.adapter.outbound.persistence" +
                    ".CheckoffRemittanceLineCiphertextSource",
                // The deposit account store: seals and opens the child an account is for; the
                // seeder writes B's accounts and their routes are probed (#588).
                "com.finaxis.platform.deposits.adapter.outbound.persistence" +
                    ".JooqDepositAccountStore",
                // The ciphertext source of the key rotation for those envelopes.
                "com.finaxis.platform.deposits.adapter.outbound.persistence" +
                    ".DepositAccountCiphertextSource",
                // A loan application's finances: sealed and opened by its store, exported and
                // erased with the member's data; the routes are probed (#608).
                "com.finaxis.platform.lending.adapter.outbound.persistence" +
                    ".JooqLoanApplicationStore",
                "com.finaxis.platform.lending.adapter.outbound.persistence" +
                    ".JooqLoanApplicationPersonalData",
                // The ciphertext source of the key rotation for those envelopes.
                "com.finaxis.platform.lending.adapter.outbound.persistence" +
                    ".LoanApplicationCiphertextSource",
                // The document store: seals an object's key; no route reaches it yet, and
                // DocumentStoreIntegrationTests refuses another tenant's read (#535).
                "com.finaxis.platform.common.documents.DocumentStoreService",
                // The purge job: destroys an abandoned upload's key in its tenant's scope.
                "com.finaxis.platform.common.documents.DocumentPurge",
                // The ciphertext source of the key rotation for those envelopes.
                "com.finaxis.platform.common.documents.adapter.outbound.persistence" +
                    ".StoredObjectCiphertextSource",
                // The blind index: seals and opens each tenant's index key, reached by the probed
                // identifier write; TenantBlindIndexIntegrationTests refuses another tenant's
                // scope (#537).
                "com.finaxis.platform.common.datakeys.TenantBlindIndexService",
                // The ciphertext source of the key rotation for those keys.
                "com.finaxis.platform.common.datakeys.adapter.outbound.persistence" +
                    ".TenantBlindIndexKeyCiphertextSource",
                // The ciphertext source of the key rotation for identifier values (#537).
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".MemberIdentifierCiphertextSource",
                // The related-party store: seals and opens contacts and identification numbers;
                // the seeder writes B's and the related-party routes are probed (#539).
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".JooqMemberRelatedPartyStore",
                // The ciphertext source of the key rotation for those envelopes.
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".MemberRelatedPartyCiphertextSource",
                // Erasure seals an empty value over an identifier, and the export opens a member's
                // envelopes; the data-subject request routes are probed (#542).
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".JooqMemberRegisterEraser",
                "com.finaxis.platform.member.adapter.outbound.persistence" +
                    ".JooqMemberExportStore",
            )
    }
}
