package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.tenantcipher.adapter.outbound.UnlistedCipherCallerFixture
import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.documents.DocumentPurge
import com.finaxis.platform.common.documents.DocumentStoreService
import com.finaxis.platform.common.documents.adapter.outbound.persistence.StoredObjectCiphertextSource
import com.finaxis.platform.deposits.adapter.outbound.persistence.DepositAccountCiphertextSource
import com.finaxis.platform.deposits.adapter.outbound.persistence.JooqDepositAccountStore
import com.finaxis.platform.lending.adapter.outbound.persistence.JooqLoanApplicationPersonalData
import com.finaxis.platform.lending.adapter.outbound.persistence.JooqLoanApplicationStore
import com.finaxis.platform.lending.adapter.outbound.persistence.LoanApplicationCiphertextSource
import com.finaxis.platform.lifecycle.adapter.outbound.persistence.JooqOrganisationSettingsStore
import com.finaxis.platform.lifecycle.adapter.outbound.persistence.OrganisationSettingCiphertextSource
import com.finaxis.platform.member.adapter.outbound.persistence.JooqCheckOffPayroll
import com.finaxis.platform.member.adapter.outbound.persistence.JooqMemberEmploymentStore
import com.finaxis.platform.member.adapter.outbound.persistence.JooqMemberExportStore
import com.finaxis.platform.member.adapter.outbound.persistence.JooqMemberIdentifierStore
import com.finaxis.platform.member.adapter.outbound.persistence.JooqMemberRegisterEraser
import com.finaxis.platform.member.adapter.outbound.persistence.JooqMemberRelatedPartyStore
import com.finaxis.platform.member.adapter.outbound.persistence.JooqMemberRevisionStore
import com.finaxis.platform.member.adapter.outbound.persistence.JooqMemberStore
import com.finaxis.platform.member.adapter.outbound.persistence.MemberEmploymentCiphertextSource
import com.finaxis.platform.member.adapter.outbound.persistence.MemberIdentifierCiphertextSource
import com.finaxis.platform.member.adapter.outbound.persistence.MemberPersonCiphertextSource
import com.finaxis.platform.member.adapter.outbound.persistence.MemberRelatedPartyCiphertextSource
import com.finaxis.platform.member.adapter.outbound.persistence.MemberRevisionCiphertextSource
import com.finaxis.platform.payments.adapter.outbound.persistence.CheckoffRemittanceLineCiphertextSource
import com.finaxis.platform.payments.adapter.outbound.persistence.ChequeCiphertextSource
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqCheckoffRemittanceStore
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqChequeStore
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqReceiptStore
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqSettlementAccountStore
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqStatementLineMatches
import com.finaxis.platform.payments.adapter.outbound.persistence.JooqStatementStore
import com.finaxis.platform.payments.adapter.outbound.persistence.MemberPayoutAccountCiphertextSource
import com.finaxis.platform.payments.adapter.outbound.persistence.PayoutBeneficiaryCipher
import com.finaxis.platform.payments.adapter.outbound.persistence.PayoutCiphertextSource
import com.finaxis.platform.payments.adapter.outbound.persistence.ReceiptCiphertextSource
import com.finaxis.platform.payments.adapter.outbound.persistence.SettlementAccountCiphertextSource
import com.finaxis.platform.payments.adapter.outbound.persistence.StatementLineCiphertextSource
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Only the data-key module and the stores that keep sensitive values (the two lifecycle stores of
 * sensitive settings, the member stores of a date of birth and of identifier values, and the
 * document store's classes for its object keys) may use the tenant cipher (#505, ADR 0060 D11;
 * follow-up 8 of the regulatory readiness report). Those classes are the only code that seals or
 * opens a tenant value, so one
 * more caller would be one more place that handles plaintext under a tenant's key, with no review
 * of its context or its logging.
 *
 * The allow-list is the real callers, named by class, not a package: each store that encrypts and
 * decrypts rows, and the source that re-seals their envelopes on a key rotation. The
 * rule covers the interface and the text extensions, which carry the same cipher.
 */
class TenantDataCipherCallerRuleTests {
    private val production: JavaClasses = ProductionClasses.all

    @Test
    fun `only the data-key module and the sensitive-value stores use the tenant cipher`() {
        noClasses()
            .that(notAllowedCaller())
            .should()
            .dependOnClassesThat()
            .haveFullyQualifiedName(TenantDataCipher::class.java.name)
            .because(
                "the tenant cipher seals and opens tenant values; only the data-key module and " +
                    "the sensitive-setting stores may hold it (see TenantDataCipher's KDoc)",
            ).check(production)

        noClasses()
            .that(notAllowedCaller())
            .should()
            .accessTargetWhere(textCipherCall("a text call of the tenant cipher"))
            .because("the text extensions are the cipher, so they follow the same allow-list")
            .check(production)
    }

    @Test
    fun `the allow-listed stores really take the cipher, so the rule is not vacuous`() {
        ALLOWED_CALLERS.forEach { name ->
            val takesCipher =
                production.get(name).constructors.any { constructor ->
                    constructor.rawParameterTypes.any {
                        it.isEquivalentTo(TenantDataCipher::class.java)
                    }
                }
            assertTrue(takesCipher, "$name must take the tenant cipher")
        }
    }

    @Test
    fun `a store outside the allow-list that uses the cipher is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the unlisted cipher caller must be refused") {
                noClasses()
                    .that(notAllowedCaller())
                    .should()
                    .dependOnClassesThat()
                    .haveFullyQualifiedName(TenantDataCipher::class.java.name)
                    .check(
                        ClassFileImporter()
                            .importPackagesOf(UnlistedCipherCallerFixture::class.java),
                    )
            }
        assertContains(failure.message.orEmpty(), "UnlistedCipherCallerFixture")
    }

    @Test
    fun `a text call of the cipher from outside the allow-list is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the unlisted text call must be refused") {
                noClasses()
                    .that(notAllowedCaller())
                    .should()
                    .accessTargetWhere(textCipherCall("a text call of the cipher"))
                    .check(
                        ClassFileImporter()
                            .importPackagesOf(UnlistedCipherCallerFixture::class.java),
                    )
            }
        assertContains(failure.message.orEmpty(), "UnlistedCipherCallerFixture")
    }

    /** A call of the cipher's text extensions, which are file-level functions of its module. */
    private fun textCipherCall(description: String): DescribedPredicate<JavaAccess<*>> =
        object : DescribedPredicate<JavaAccess<*>>(description) {
            override fun test(input: JavaAccess<*>): Boolean =
                input.targetOwner.name == TENANT_DATA_KEYS_FILE &&
                    input.target.name in TEXT_EXTENSIONS
        }

    /**
     * Everything that is not the data-key module or one of the two allow-listed stores, their
     * nested and lambda classes included (`Name$...`).
     */
    private fun notAllowedCaller(): DescribedPredicate<JavaClass> =
        object : DescribedPredicate<JavaClass>("are not allowed to use the tenant cipher") {
            override fun test(input: JavaClass): Boolean =
                !input.packageName.startsWith(DATA_KEYS_PACKAGE) &&
                    ALLOWED_CALLERS.none { input.name == it || input.name.startsWith("$it\$") }
        }

    private companion object {
        const val DATA_KEYS_PACKAGE = "com.finaxis.platform.common.datakeys"
        const val TENANT_DATA_KEYS_FILE = "com.finaxis.platform.common.datakeys.TenantDataKeysKt"
        val TEXT_EXTENSIONS = setOf("encryptText", "decryptText")
        val ALLOWED_CALLERS =
            setOf(
                JooqOrganisationSettingsStore::class.java.name,
                OrganisationSettingCiphertextSource::class.java.name,
                JooqMemberStore::class.java.name,
                MemberPersonCiphertextSource::class.java.name,
                JooqMemberIdentifierStore::class.java.name,
                MemberIdentifierCiphertextSource::class.java.name,
                JooqMemberRelatedPartyStore::class.java.name,
                MemberRelatedPartyCiphertextSource::class.java.name,
                // A member change's old and new values (#545).
                JooqMemberRevisionStore::class.java.name,
                MemberRevisionCiphertextSource::class.java.name,
                JooqMemberEmploymentStore::class.java.name,
                MemberEmploymentCiphertextSource::class.java.name,
                // An employer finds its staff by them on a deduction schedule (#575).
                JooqCheckOffPayroll::class.java.name,
                // The society's own account numbers at its banks and providers (#568).
                JooqSettlementAccountStore::class.java.name,
                SettlementAccountCiphertextSource::class.java.name,
                // Who paid and what a statement line says about it (#571).
                JooqStatementStore::class.java.name,
                StatementLineCiphertextSource::class.java.name,
                // Where a member is paid, on their account and on each payout (#572).
                PayoutBeneficiaryCipher::class.java.name,
                MemberPayoutAccountCiphertextSource::class.java.name,
                PayoutCiphertextSource::class.java.name,
                // What a payer typed (#573).
                JooqReceiptStore::class.java.name,
                ReceiptCiphertextSource::class.java.name,
                // A member's cheque: who drew it and the bank it is on (#580).
                JooqChequeStore::class.java.name,
                ChequeCiphertextSource::class.java.name,
                // An employer's list: whom each line pays (#581).
                JooqCheckoffRemittanceStore::class.java.name,
                CheckoffRemittanceLineCiphertextSource::class.java.name,
                // What a statement line says of who paid, read to find the member (#579).
                JooqStatementLineMatches::class.java.name,
                // The child a savings account is for (#588).
                JooqDepositAccountStore::class.java.name,
                DepositAccountCiphertextSource::class.java.name,
                // What an applicant for a loan earns and owes, kept, exported and erased (#608).
                JooqLoanApplicationStore::class.java.name,
                JooqLoanApplicationPersonalData::class.java.name,
                LoanApplicationCiphertextSource::class.java.name,
                // The document store seals and opens each object's key; the purge destroys one;
                // the source re-seals them on a rotation (#535).
                DocumentStoreService::class.java.name,
                DocumentPurge::class.java.name,
                StoredObjectCiphertextSource::class.java.name,
                // Erasure overwrites an identifier's envelope with a sealed empty value (#542).
                JooqMemberExportStore::class.java.name,
                JooqMemberRegisterEraser::class.java.name,
            )
    }
}
