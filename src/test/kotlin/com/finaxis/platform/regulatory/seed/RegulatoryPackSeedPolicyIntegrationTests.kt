package com.finaxis.platform.regulatory.seed

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDigest
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionInForceReads
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.RegulatoryMoney
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.application.resolution.ContentMismatchReason
import com.finaxis.platform.regulatory.application.resolution.ContentVerdict
import com.finaxis.platform.regulatory.application.resolution.PackVersionContentCheck
import com.finaxis.platform.regulatory.application.resolution.PackVersionContentSweep
import com.finaxis.platform.regulatory.application.resolution.PolicyTamper
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.MonthDay
import java.time.ZoneId
import java.util.Currency
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The seed contract end to end (#511, Task 4): the four packs V64 seeded, read through the
 * #510 policy port and the content check and sweep that guard it. Every expectation is derived
 * from [RegulatoryPackSeedV1], never typed here, and the test changes nothing: tampering runs as
 * the application role inside a transaction that is rolled back, so no seeded row is committed to.
 *
 * Proven here: `forPack` resolves each pack on its effective date and today and refuses the day
 * before with `regulatory.pack_version_missing`; each of the 40 accessors of each snapshot returns
 * the seeded value or refuses `regulatory.parameter_missing` for a key the version omits; the
 * content check verifies each seeded version to exactly the definition's parameters; the daily
 * sweep does not report any of the four seeded version ids; and tampering with a seeded version
 * (a re-pointed revision, a changed digest, a second `APPROVE` row) is still detected, and the
 * sweep reports a tampered seeded version by its id.
 *
 * The sweep assertions are narrowed to the four seeded version ids: the shared database holds the
 * other classes' versions, so no global count is asserted.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryPackSeedPolicyIntegrationTests(
    private val policy: RegulatoryPolicy,
    private val packs: RegulatoryPackStore,
    appDsl: DSLContext,
    private val transactions: TransactionTemplate,
    database: IsolatedPostgresDatabase,
) {
    // Field-injected to keep the constructor within detekt's six parameters (test precedent).
    @Autowired
    private lateinit var check: PackVersionContentCheck

    @Autowired
    private lateinit var sweep: PackVersionContentSweep

    @Autowired
    private lateinit var versions: RegulatoryPackVersionInForceReads

    @Autowired
    private lateinit var stored: RegulatoryPackVersionStore

    private val mapper = ObjectMapper()
    private val dsl: DSLContext = database.ownerDsl

    private val tamper = PolicyTamper(appDsl, dsl)

    @AfterEach
    fun restoreTampered() = tamper.restore()

    private val schema = RegulatorySchemaFixture(appDsl, dsl)

    /**
     * Fixed dates, not today: version 1 governs 2026-01-01 to 2026-12-31 and version 2 from
     * 2027-01-01 (`V66`, readiness follow-up 3); a clock-based expectation would move on that day.
     */
    @Test
    fun `forPack resolves version 1 to 2026-12-31 and version 2 from 2027-01-01`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val version = seededVersionAt(seed, RegulatoryPackSeedV1.EFFECTIVE_FROM)
            listOf(RegulatoryPackSeedV1.EFFECTIVE_FROM, RegulatoryPackSeedV2.V1_EFFECTIVE_TO)
                .forEach { date ->
                    val snapshot = policy.forPack(seed.packCode, date)

                    assertEquals(version.id, snapshot.packVersionId, "${seed.packCode} on $date")
                    assertEquals(1, snapshot.versionNumber, "${seed.packCode} on $date")
                    assertEquals(
                        RegulatoryPackSeedV1.EFFECTIVE_FROM,
                        snapshot.effectiveFrom,
                        "${seed.packCode} on $date",
                    )
                }

            val successor = seededVersionAt(seed, RegulatoryPackSeedV2.EFFECTIVE_FROM)
            val snapshot = policy.forPack(seed.packCode, RegulatoryPackSeedV2.EFFECTIVE_FROM)
            assertEquals(successor.id, snapshot.packVersionId, "${seed.packCode} from 2027-01-01")
            assertEquals(RegulatoryPackSeedV2.VERSION_NUMBER, snapshot.versionNumber, seed.packCode)
            assertEquals(
                RegulatoryPackSeedV2.EFFECTIVE_FROM,
                snapshot.effectiveFrom,
                "${seed.packCode} from 2027-01-01",
            )
        }
    }

    @Test
    fun `weekendDays refuses on version 1 and is SATURDAY, SUNDAY on version 2`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val onVersion1 = policy.forPack(seed.packCode, RegulatoryPackSeedV1.EFFECTIVE_FROM)
            val refusal =
                assertFailsWith<ApplicationException> { onVersion1.weekendDays() }
            assertEquals(RegulatoryPolicyErrors.PARAMETER_MISSING, refusal.code, seed.packCode)

            val onVersion2 = policy.forPack(seed.packCode, RegulatoryPackSeedV2.EFFECTIVE_FROM)
            assertEquals(
                setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY),
                onVersion2.weekendDays(),
                "${seed.packCode} version 2",
            )
        }
    }

    @Test
    fun `each version 2 returns its seeded values, the weekend included`() {
        RegulatoryPackSeedV2.packs.forEach { seed ->
            val snapshot = policy.forPack(seed.packCode, RegulatoryPackSeedV2.EFFECTIVE_FROM)
            assertEquals(RegulatoryPackSeedV2.VERSION_NUMBER, snapshot.versionNumber, seed.packCode)
            accessors.forEach { (key, read) ->
                val where = "${seed.packCode} v2 $key"
                val parameter = seed.parameters.singleOrNull { it.key == key }
                when {
                    key == RegulatoryPackSeedV2.WEEKEND_KEY -> {
                        assertEquals(
                            setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY),
                            read(snapshot),
                            where,
                        )
                    }

                    parameter != null -> {
                        assertSameValue(where, expectedValue(parameter), read(snapshot))
                    }

                    else -> {
                        val refusal = assertFailsWith<ApplicationException> { read(snapshot) }
                        assertEquals(RegulatoryPolicyErrors.PARAMETER_MISSING, refusal.code, where)
                    }
                }
            }
        }
    }

    @Test
    fun `forPack refuses the day before the seeded start with pack_version_missing`() {
        val dayBefore = RegulatoryPackSeedV1.EFFECTIVE_FROM.minusDays(1)
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val refusal =
                assertFailsWith<ApplicationException> { policy.forPack(seed.packCode, dayBefore) }

            assertEquals(RegulatoryPolicyErrors.PACK_VERSION_MISSING, refusal.code, seed.packCode)
        }
    }

    @Test
    fun `every accessor of every seeded pack returns its seeded value or refuses`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val snapshot = policy.forPack(seed.packCode, RegulatoryPackSeedV1.EFFECTIVE_FROM)
            val listed = (seed.parameters.map { it.key } + seed.omitted.map { it.key }).sorted()

            assertEquals(
                accessors.keys.sorted(),
                listed,
                "${seed.packCode}: the seeded and omitted keys are exactly the accessors",
            )
            accessors.forEach { (key, read) ->
                val where = "${seed.packCode} $key"
                val parameter = seed.parameters.singleOrNull { it.key == key }
                if (parameter != null) {
                    assertSameValue(where, expectedValue(parameter), read(snapshot))
                } else {
                    val refusal = assertFailsWith<ApplicationException> { read(snapshot) }
                    assertEquals(RegulatoryPolicyErrors.PARAMETER_MISSING, refusal.code, where)
                    assertTrue(seed.omitted.any { it.key == key }, "$where is omitted")
                }
            }
        }
    }

    @Test
    fun `the content check verifies each seeded version to the definition's parameters`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val verdict = check.check(seededVersion(seed), seededPack(seed))

            val verified = assertIs<ContentVerdict.Verified>(verdict, seed.packCode)
            assertEquals(
                seed.parameters
                    .map { listOf(it.key, it.valueType.name, it.canonicalValueJson) }
                    .sortedBy { it[0] },
                verified.parameters
                    .map {
                        listOf(it.parameterKey, it.valueType.name, it.canonicalValueJson)
                    }.sortedBy { it[0] },
                seed.packCode,
            )
        }
    }

    @Test
    fun `the daily sweep reports none of the eight seeded versions`() {
        val result = sweep.run()

        // The count is a floor, not a total: the eight seeded ids must have been walked, so a
        // sweep that walked nothing cannot pass by reporting nothing.
        assertTrue(result.checked >= seededIds().size, "the sweep walked the seeds")
        assertEquals(emptyList(), seededIds().filter { it in result.mismatched })
    }

    @Test
    fun `a re-pointed seeded revision is an APPROVAL_DIGEST mismatch`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val version = seededVersion(seed)

            val verdict =
                verdictAfter(version.id) {
                    tamper.copyRevisionChangingCitation(version.id)
                    tamper.repoint(version.id, 2, revisedDigest(seed))
                }

            assertEquals(
                ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_DIGEST),
                verdict,
                seed.packCode,
            )
        }
    }

    @Test
    fun `a changed digest on a seeded version alone is a DIGEST mismatch`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val version = seededVersion(seed)

            val verdict =
                verdictAfter(version.id) {
                    tamper.repoint(version.id, 1, "0".repeat(DIGEST_LENGTH))
                }

            assertEquals(
                ContentVerdict.Mismatch(ContentMismatchReason.DIGEST),
                verdict,
                seed.packCode,
            )
        }
    }

    @Test
    fun `a second APPROVE row on a seeded version is APPROVAL_RECORD_AMBIGUOUS`() {
        RegulatoryPackSeedV1.packs.forEach { seed ->
            val version = seededVersion(seed)

            val verdict =
                verdictAfter(version.id) {
                    schema.insertLogRow(version.id, RegulatoryPackVersionTransition.APPROVE.name)
                }

            assertEquals(
                ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_RECORD_AMBIGUOUS),
                verdict,
                seed.packCode,
            )
        }
    }

    /**
     * Every seeded version is tampered inside the transaction, then the sweep runs there and the
     * transaction is rolled back. The sweep evicts the four seeded snapshots from the shared
     * cache, which only forces a re-verification of the committed, untampered rows: they verify.
     */
    @Test
    fun `the daily sweep reports every tampered seeded version by id`() {
        // Only version 1 of each pack is tampered here; version 2 is clean and must not be named.
        val versionIds = seededVersionIds()

        val result =
            transactions.execute { status ->
                RegulatoryPackSeedV1.packs.forEach { seed ->
                    val version = seededVersion(seed)
                    tamper.copyRevisionChangingCitation(version.id)
                    tamper.repoint(version.id, 2, revisedDigest(seed))
                }
                sweep.run().also { status.setRollbackOnly() }
            }

        val reported = checkNotNull(result).mismatched
        assertEquals(versionIds.sorted(), versionIds.filter { it in reported }.sorted())
    }

    /**
     * Runs the content check of the version [versionId] after [tamper] has written to it as the
     * application role, then rolls the whole transaction back, so no tampered row is ever
     * committed. The version is read again inside the transaction, after the tamper, as #510 does.
     */
    private fun verdictAfter(
        versionId: UUID,
        tamper: () -> Unit,
    ): ContentVerdict =
        checkNotNull(
            transactions.execute { status ->
                tamper()
                val version = checkNotNull(stored.findById(versionId))
                val pack = checkNotNull(packs.findById(version.packId))
                check.check(version, pack).also { status.setRollbackOnly() }
            },
        )

    private fun seededPack(seed: SeedPack): RegulatoryPack =
        checkNotNull(packs.findByCode(seed.packCode)) { "${seed.packCode} is seeded" }

    /** The version of [seed] in force on [date]: version 1 (V64) or version 2 (V66). */
    private fun seededVersionAt(
        seed: SeedPack,
        date: LocalDate,
    ): RegulatoryPackVersion =
        checkNotNull(versions.findInForce(seededPack(seed).id, date)) {
            "${seed.packCode} has a version in force on $date"
        }

    /** Version 1 of [seed], the one V64 approved and V66 superseded. */
    private fun seededVersion(seed: SeedPack): RegulatoryPackVersion =
        seededVersionAt(seed, RegulatoryPackSeedV1.EFFECTIVE_FROM)

    /** The ids of the four version 1s, in force on the seeded start date. */
    private fun seededVersionIds(): List<UUID> =
        RegulatoryPackSeedV1.packs.map { seededVersion(it).id }

    /** The ids of the eight seeded versions, the only ids the sweep assertions name. */
    private fun seededIds(): List<UUID> =
        RegulatoryPackSeedV1.packs.flatMap { seed ->
            listOf(
                seededVersion(seed).id,
                seededVersionAt(seed, RegulatoryPackSeedV2.EFFECTIVE_FROM).id,
            )
        }

    /**
     * The digest of revision 2 of [seed] with its citation for `market_currency` changed, the
     * digest [PolicyTamper.repointWithChangedCitation] computes for a fake pack, here over the
     * seeded parameters.
     */
    private fun revisedDigest(seed: SeedPack): String =
        PackVersionDigest.of(
            seed.packCode,
            1,
            RegulatoryPackSeedV1.EFFECTIVE_FROM,
            seed.parameters.map {
                ValidatedParameter(
                    parameterKey = it.key,
                    valueType = it.valueType,
                    canonicalValueJson = it.canonicalValueJson,
                    sourceCitation =
                        if (it.key == PolicyTamper.MARKET_CURRENCY) {
                            PolicyTamper.CHANGED_CITATION
                        } else {
                            it.citation
                        },
                )
            },
        )

    /** The typed value the accessor must return for [parameter], read from its canonical JSON. */
    private fun expectedValue(parameter: SeedParameter): Any {
        val node: JsonNode = mapper.readTree(parameter.canonicalValueJson)
        return when (parameter.valueType) {
            RegulatoryParameterValueType.LANGUAGE_LIST -> node.map { it.asText() }
            RegulatoryParameterValueType.LANGUAGE -> node.asText()
            RegulatoryParameterValueType.CURRENCY -> Currency.getInstance(node.asText())
            RegulatoryParameterValueType.TIMEZONE -> ZoneId.of(node.asText())
            RegulatoryParameterValueType.MONTH_DAY -> monthDayOf(node.asText())
            RegulatoryParameterValueType.MONEY -> moneyOf(node)
            RegulatoryParameterValueType.PERCENT -> BigDecimal(node.asText())
            else -> error("The seed contract does not type ${parameter.key}")
        }
    }

    private fun monthDayOf(text: String): MonthDay {
        val (month, day) = text.split("-").map { it.toInt() }
        return MonthDay.of(month, day)
    }

    private fun moneyOf(node: JsonNode): RegulatoryMoney =
        RegulatoryMoney(
            amount = BigDecimal(node["amount"].asText()),
            currency = Currency.getInstance(node["currency"].asText()),
        )

    /** Decimal amounts compare by value (scale aside), money by amount and currency. */
    private fun assertSameValue(
        where: String,
        expected: Any,
        actual: Any,
    ) {
        when (expected) {
            is BigDecimal -> {
                assertEquals(0, expected.compareTo(actual as BigDecimal), where)
            }

            is RegulatoryMoney -> {
                val money = actual as RegulatoryMoney
                assertEquals(0, expected.amount.compareTo(money.amount), where)
                assertEquals(expected.currency, money.currency, where)
            }

            else -> {
                assertEquals(expected, actual, where)
            }
        }
    }

    private companion object {
        const val DIGEST_LENGTH = 64

        /** Each catalogue key, read through its accessor on a snapshot (#510, #521, #524). */
        val accessors: Map<String, (PolicySnapshot) -> Any> =
            linkedMapOf(
                RegulatoryParameterCatalog.SUPPORTED_LANGUAGES to
                    { s: PolicySnapshot -> s.supportedLanguages() },
                RegulatoryParameterCatalog.DEFAULT_LANGUAGE to
                    { s: PolicySnapshot -> s.defaultLanguage() },
                RegulatoryParameterCatalog.MARKET_CURRENCY to
                    { s: PolicySnapshot -> s.marketCurrency() },
                RegulatoryParameterCatalog.MARKET_TIMEZONE to
                    { s: PolicySnapshot -> s.marketTimezone() },
                RegulatoryParameterCatalog.MEMBER_IDENTITY_DOCUMENT to
                    { s: PolicySnapshot -> s.identity.memberIdentityDocument() },
                RegulatoryParameterCatalog.IDENTITY_VERIFICATION_SOURCE to
                    { s: PolicySnapshot -> s.identity.identityVerificationSource() },
                RegulatoryParameterCatalog.MEMBER_TAX_IDENTIFIER_REQUIRED to
                    { s: PolicySnapshot -> s.identity.memberTaxIdentifierRequired() },
                RegulatoryParameterCatalog.INDIVIDUAL_REQUIRED_DOCUMENTS to
                    { s: PolicySnapshot -> s.identity.individualRequiredDocuments() },
                RegulatoryParameterCatalog.ENTITY_REQUIRED_DOCUMENTS to
                    { s: PolicySnapshot -> s.identity.entityRequiredDocuments() },
                RegulatoryParameterCatalog.ENTITY_REQUIRED_IDENTIFIERS to
                    { s: PolicySnapshot -> s.identity.entityRequiredIdentifiers() },
                RegulatoryParameterCatalog.KYC_REFRESH_MONTHS to
                    { s: PolicySnapshot -> s.identity.kycRefreshMonths() },
                RegulatoryParameterCatalog.DATA_SUBJECT_RESPONSE_DAYS to
                    { s: PolicySnapshot -> s.identity.dataSubjectResponseDays() },
                RegulatoryParameterCatalog.MAX_EXIT_NOTICE_DAYS to
                    { s: PolicySnapshot -> s.bylaws.maxExitNoticeDays() },
                RegulatoryParameterCatalog.MIN_DORMANCY_MONTHS to
                    { s: PolicySnapshot -> s.bylaws.minDormancyMonths() },
                RegulatoryParameterCatalog.FINANCIAL_YEAR_START to
                    { s: PolicySnapshot -> s.financialYearStart() },
                RegulatoryParameterCatalog.MIN_CORE_CAPITAL_AMOUNT to
                    { s: PolicySnapshot -> s.minCoreCapitalAmount() },
                RegulatoryParameterCatalog.MIN_CORE_CAPITAL_TO_TOTAL_ASSETS_PCT to
                    { s: PolicySnapshot -> s.minCoreCapitalToTotalAssetsPct() },
                RegulatoryParameterCatalog.MIN_INSTITUTIONAL_CAPITAL_TO_TOTAL_ASSETS_PCT to
                    { s: PolicySnapshot -> s.minInstitutionalCapitalToTotalAssetsPct() },
                RegulatoryParameterCatalog.MIN_NET_INSTITUTIONAL_CAPITAL_TO_TOTAL_ASSETS_PCT to
                    { s: PolicySnapshot -> s.minNetInstitutionalCapitalToTotalAssetsPct() },
                RegulatoryParameterCatalog.MIN_CORE_CAPITAL_TO_DEPOSITS_PCT to
                    { s: PolicySnapshot -> s.minCoreCapitalToDepositsPct() },
                RegulatoryParameterCatalog.MIN_RETAINED_AND_RESERVES_SHARE_OF_CORE_CAPITAL_PCT to
                    { s: PolicySnapshot -> s.minRetainedAndReservesShareOfCoreCapitalPct() },
                RegulatoryParameterCatalog.MIN_LIQUIDITY_RATIO_PCT to
                    { s: PolicySnapshot -> s.minLiquidityRatioPct() },
                RegulatoryParameterCatalog.MAX_EXTERNAL_BORROWING_TO_TOTAL_ASSETS_PCT to
                    { s: PolicySnapshot -> s.maxExternalBorrowingToTotalAssetsPct() },
                RegulatoryParameterCatalog.AUTHORITY_LIMITS_REQUIRED to
                    { s: PolicySnapshot -> s.authorityLimitsRequired() },
                RegulatoryParameterCatalog.BUSINESS_DAY_CONVENTION to
                    { s: PolicySnapshot -> s.businessDayConvention() },
                RegulatoryParameterCatalog.WEEKEND_DAYS to
                    { s: PolicySnapshot -> s.weekendDays() },
                RegulatoryParameterCatalog.REQUIRED_CLASSIFICATION_SCHEMES to
                    { s: PolicySnapshot -> s.requiredClassificationSchemes() },
                RegulatoryParameterCatalog.RESERVE_TRANSFER_MIN_OF_SURPLUS to
                    { s: PolicySnapshot -> s.reserveTransferMinOfSurplus() },
                RegulatoryParameterCatalog.SHARE_REFUND_ALLOWED to
                    { s: PolicySnapshot -> s.shares.shareRefundAllowed() },
                RegulatoryParameterCatalog.COMPULSORY_SHARES_SEIZABLE to
                    { s: PolicySnapshot -> s.shares.compulsorySharesSeizable() },
                RegulatoryParameterCatalog.SHARE_TERMS_INCREASE_REQUIRES_APPROVAL to
                    { s: PolicySnapshot -> s.shares.shareTermsIncreaseRequiresApproval() },
                RegulatoryParameterCatalog.MAX_SHARE_OWNERSHIP_PERCENT to
                    { s: PolicySnapshot -> s.shares.maxShareOwnershipPercent() },
                RegulatoryParameterCatalog.SHARE_TRANSFER_ALLOWED to
                    { s: PolicySnapshot -> s.shares.shareTransferAllowed() },
                RegulatoryParameterCatalog.SHARE_TRANSFER_MIN_HOLDING_MONTHS to
                    { s: PolicySnapshot -> s.shares.shareTransferMinHoldingMonths() },
                RegulatoryParameterCatalog.SHARE_OFFSET_NOTICE_DAYS to
                    { s: PolicySnapshot -> s.shares.shareOffsetNoticeDays() },
                RegulatoryParameterCatalog.DIVIDEND_ALLOWED_BASES to
                    { s: PolicySnapshot -> s.shares.dividendAllowedBases() },
                RegulatoryParameterCatalog.SHARE_BUILDUP_INITIAL_PERCENT to
                    { s: PolicySnapshot -> s.shares.shareBuildupInitialPercent() },
                RegulatoryParameterCatalog.SHARE_BUILDUP_MONTHS to
                    { s: PolicySnapshot -> s.bylaws.shareBuildupMonths() },
                RegulatoryParameterCatalog.DIVIDEND_REQUIRES_REGULATOR_APPROVAL to
                    { s: PolicySnapshot -> s.shares.dividendRequiresRegulatorApproval() },
                RegulatoryParameterCatalog.DIVIDEND_WITHHOLDING_TAX_PERCENT to
                    { s: PolicySnapshot -> s.shares.dividendWithholdingTaxPercent() },
                RegulatoryParameterCatalog.RECONCILIATION_RESOLVE_DAYS to
                    { s: PolicySnapshot -> s.reconciliation.reconciliationResolveDays() },
                RegulatoryParameterCatalog.RECONCILIATION_ESCALATE_DAYS to
                    { s: PolicySnapshot -> s.reconciliation.reconciliationEscalateDays() },
                RegulatoryParameterCatalog.DEPOSIT_PRODUCT_TYPES_ALLOWED to
                    { s: PolicySnapshot -> s.deposits.depositProductTypesAllowed() },
                RegulatoryParameterCatalog.MEMBER_TO_MEMBER_TRANSFER_ALLOWED to
                    { s: PolicySnapshot -> s.deposits.memberToMemberTransferAllowed() },
                RegulatoryParameterCatalog.INTEREST_WITHHOLDING_TAX_PERCENT to
                    { s: PolicySnapshot -> s.deposits.interestWithholdingTaxPercent() },
                RegulatoryParameterCatalog.SAVINGS_DORMANCY_MONTHS to
                    { s: PolicySnapshot -> s.deposits.savingsDormancyMonths() },
                RegulatoryParameterCatalog.UNCLAIMED_AFTER_MONTHS to
                    { s: PolicySnapshot -> s.deposits.unclaimedAfterMonths() },
                RegulatoryParameterCatalog.UNCLAIMED_AFTER_MONTHS_RENEWING_TERM to
                    { s: PolicySnapshot -> s.deposits.unclaimedAfterMonthsRenewingTerm() },
                RegulatoryParameterCatalog.UNCLAIMED_DESTINATION to
                    { s: PolicySnapshot -> s.deposits.unclaimedDestination() },
                RegulatoryParameterCatalog.UNCLAIMED_NOTICE_DAYS to
                    { s: PolicySnapshot -> s.deposits.unclaimedNoticeDays() },
                RegulatoryParameterCatalog.UNCLAIMED_NEEDS_GENERAL_MEETING to
                    { s: PolicySnapshot -> s.deposits.unclaimedNeedsGeneralMeeting() },
                RegulatoryParameterCatalog.DEPOSIT_REFUND_MAX_DAYS to
                    { s: PolicySnapshot -> s.deposits.depositRefundMaxDays() },
                RegulatoryParameterCatalog.DEPOSIT_OFFSET_NOTICE_DAYS to
                    { s: PolicySnapshot -> s.deposits.depositOffsetNoticeDays() },
                RegulatoryParameterCatalog.LOAN_COMMITTEE_REQUIRED to
                    { s: PolicySnapshot -> s.lending.loanCommitteeRequired() },
                RegulatoryParameterCatalog.LOAN_MAX_TERM_MONTHS to
                    { s: PolicySnapshot -> s.lending.loanMaxTermMonths() },
                RegulatoryParameterCatalog.LOAN_PREPAYMENT_CHARGE_ALLOWED to
                    { s: PolicySnapshot -> s.lending.loanPrepaymentChargeAllowed() },
                RegulatoryParameterCatalog.LOAN_SECURITY_RULE to
                    { s: PolicySnapshot -> s.lending.loanSecurityRule() },
                RegulatoryParameterCatalog.LOAN_PRODUCT_NEEDS_AUTHORITY to
                    { s: PolicySnapshot -> s.lending.loanProductNeedsAuthority() },
                RegulatoryParameterCatalog.DELINQUENT_INTEREST_CAPPED to
                    { s: PolicySnapshot -> s.lending.delinquentInterestCapped() },
                RegulatoryParameterCatalog.LOAN_DELINQUENT_AFTER_DAYS to
                    { s: PolicySnapshot -> s.lending.loanDelinquentAfterDays() },
                RegulatoryParameterCatalog.LOAN_APPLICATION_REQUIRED_FIELDS to
                    { s: PolicySnapshot -> s.lending.loanApplicationRequiredFields() },
                RegulatoryParameterCatalog.LOAN_DECISION_DAYS to
                    { s: PolicySnapshot -> s.lending.loanDecisionDays() },
                RegulatoryParameterCatalog.LOAN_REFUSED_WHILE_IN_DEFAULT to
                    { s: PolicySnapshot -> s.lending.loanRefusedWhileInDefault() },
                RegulatoryParameterCatalog.SINGLE_BORROWER_SECURED_PERCENT to
                    { s: PolicySnapshot -> s.lending.singleBorrowerSecuredPercent() },
                RegulatoryParameterCatalog.SINGLE_BORROWER_OTHER_PERCENT to
                    { s: PolicySnapshot -> s.lending.singleBorrowerOtherPercent() },
            )
    }
}
