package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.catalog.CatalogueSamples
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.policy.BusinessDayConvention
import com.finaxis.platform.regulatory.application.policy.BylawLimitsPolicy
import com.finaxis.platform.regulatory.application.policy.DepositsPolicy
import com.finaxis.platform.regulatory.application.policy.IdentityPolicy
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import com.finaxis.platform.regulatory.application.policy.LendingPolicy
import com.finaxis.platform.regulatory.application.policy.MemberIdentityDocument
import com.finaxis.platform.regulatory.application.policy.PolicySnapshot
import com.finaxis.platform.regulatory.application.policy.ReconciliationPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryMoney
import com.finaxis.platform.regulatory.application.policy.ShareTermsPolicy
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.MonthDay
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Currency
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PolicySnapshotTests {
    private val effectiveFrom: LocalDate = LocalDate.of(2050, 1, 1)

    private fun version(): RegulatoryPackVersion =
        RegulatoryPackVersion(
            id = uuidV7(),
            packId = uuidV7(),
            versionNumber = 3,
            status = RegulatoryPackVersionStatus.APPROVED,
            statusReason = null,
            effectiveFrom = effectiveFrom,
            effectiveTo = null,
            changeSummary = "Initial values.",
            parameterRevision = 1,
            contentDigest = "0".repeat(64),
            proposedBy = uuidV7(),
            submittedBy = uuidV7(),
            submittedAt = OffsetDateTime.parse("2049-06-01T00:00:00Z"),
            approvedBy = uuidV7(),
            approvedAt = OffsetDateTime.parse("2049-06-02T00:00:00Z"),
            rowVersion = 1,
        )

    private fun snapshot(parameters: List<ValidatedParameter>): PolicySnapshot =
        PolicySnapshots.of(version(), parameters)

    private fun tanzanian(): PolicySnapshot = snapshot(PolicyParameterSets.validated("TIER3A"))

    @Test
    fun `the snapshot records its version id, number and start`() {
        val version = version()
        val snapshot = PolicySnapshots.of(version, PolicyParameterSets.validated("TIER3A"))

        assertEquals(version.id, snapshot.packVersionId)
        assertEquals(version.versionNumber, snapshot.versionNumber)
        assertEquals(version.effectiveFrom, snapshot.effectiveFrom)
        assertEquals(version.packId, snapshot.packId)
    }

    @Test
    fun `the required classification schemes are the set the version names`() {
        val key = RegulatoryParameterCatalog.REQUIRED_CLASSIFICATION_SCHEMES

        assertEquals(
            setOf("CASH_FLOW", "EQUITY_COMPONENT"),
            tanzanian().requiredClassificationSchemes(),
        )
        assertEquals(emptySet(), snapshot(withValue(key, "[]")).requiredClassificationSchemes())
        assertFailsWith<UnsupportedOperationException> {
            (tanzanian().requiredClassificationSchemes() as MutableSet<String>).add("X")
        }
    }

    @Test
    fun `a version without the key refuses the required schemes`() {
        val without =
            PolicyParameterSets.validated("TIER3A").filterNot {
                it.parameterKey == RegulatoryParameterCatalog.REQUIRED_CLASSIFICATION_SCHEMES
            }

        val refusal =
            assertFailsWith<ConflictException> {
                snapshot(without).requiredClassificationSchemes()
            }

        assertEquals("regulatory.parameter_missing", refusal.code)
    }

    @Test
    fun `the reserve minimum is the percentage the version holds`() {
        val key = RegulatoryParameterCatalog.RESERVE_TRANSFER_MIN_OF_SURPLUS

        assertEquals(
            BigDecimal("20.5"),
            snapshot(withValue(key, "\"20.5\"")).reserveTransferMinOfSurplus(),
        )
    }

    @Test
    fun `a version without the key refuses the reserve minimum`() {
        val without =
            PolicyParameterSets.validated("TIER3A").filterNot {
                it.parameterKey == RegulatoryParameterCatalog.RESERVE_TRANSFER_MIN_OF_SURPLUS
            }

        val refusal =
            assertFailsWith<ConflictException> {
                snapshot(without).reserveTransferMinOfSurplus()
            }

        assertEquals("regulatory.parameter_missing", refusal.code)
    }

    @Test
    fun `the share ownership cap is the percentage the version holds`() {
        val key = RegulatoryParameterCatalog.MAX_SHARE_OWNERSHIP_PERCENT

        assertEquals(
            BigDecimal("12.5"),
            snapshot(withValue(key, "\"12.5\"")).shares.maxShareOwnershipPercent(),
        )
    }

    @Test
    fun `the months shares are held may be none`() {
        val key = RegulatoryParameterCatalog.SHARE_TRANSFER_MIN_HOLDING_MONTHS

        listOf(0L, 24L).forEach {
            assertEquals(
                it,
                snapshot(withValue(key, "$it")).shares.shareTransferMinHoldingMonths(),
            )
        }
    }

    @Test
    fun `the share view returns what the version holds, each from its own key`() {
        val keys =
            listOf(
                RegulatoryParameterCatalog.SHARE_REFUND_ALLOWED,
                RegulatoryParameterCatalog.COMPULSORY_SHARES_SEIZABLE,
                RegulatoryParameterCatalog.SHARE_TERMS_INCREASE_REQUIRES_APPROVAL,
            )

        keys.forEach { falseKey ->
            val shares = snapshot(withValue(falseKey, "false")).shares

            assertEquals(
                keys.map { it != falseKey },
                listOf(
                    shares.shareRefundAllowed(),
                    shares.compulsorySharesSeizable(),
                    shares.shareTermsIncreaseRequiresApproval(),
                ),
                falseKey,
            )
        }
    }

    @Test
    fun `every accessor returns the typed value of a TIER3A version`() {
        val snapshot = tanzanian()

        assertEquals(listOf("en", "sw"), snapshot.supportedLanguages())
        assertEquals("en", snapshot.defaultLanguage())
        assertEquals(Currency.getInstance("TZS"), snapshot.marketCurrency())
        assertEquals(ZoneId.of("Africa/Dar_es_Salaam"), snapshot.marketTimezone())
        assertEquals(
            setOf(MemberIdentityDocument.NATIONAL_ID),
            snapshot.identity.memberIdentityDocument(),
        )
        assertEquals(
            IdentityVerificationSource.NIDA,
            snapshot.identity.identityVerificationSource(),
        )
        assertEquals(MonthDay.of(1, 1), snapshot.financialYearStart())
        assertEquals(
            RegulatoryMoney(BigDecimal("10000000"), Currency.getInstance("TZS")),
            snapshot.minCoreCapitalAmount(),
        )
        assertEquals(BigDecimal("8"), snapshot.minCoreCapitalToTotalAssetsPct())
        assertEquals(BigDecimal("6"), snapshot.minInstitutionalCapitalToTotalAssetsPct())
        assertEquals(BigDecimal("7"), snapshot.minNetInstitutionalCapitalToTotalAssetsPct())
        assertEquals(BigDecimal("5"), snapshot.minCoreCapitalToDepositsPct())
        assertEquals(BigDecimal("50"), snapshot.minRetainedAndReservesShareOfCoreCapitalPct())
        assertEquals(BigDecimal("15"), snapshot.minLiquidityRatioPct())
        assertEquals(BigDecimal("25"), snapshot.maxExternalBorrowingToTotalAssetsPct())
        assertEquals(true, snapshot.authorityLimitsRequired())
        assertEquals(BusinessDayConvention.FOLLOWING, snapshot.businessDayConvention())
        assertEquals(setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), snapshot.weekendDays())
    }

    @Test
    fun `a key the version does not hold refuses its accessor`() {
        val parameters =
            RegulatoryParameterCatalog
                .checkVersion("TIER3A", CatalogueSamples.validVersion("TIER3A"))
                .requireValid()
        val snapshot = snapshot(parameters)

        val refusal =
            assertFailsWith<ConflictException> { snapshot.businessDayConvention() }

        assertEquals("regulatory.parameter_missing", refusal.code)
        assertTrue(refusal.safeDetail.contains("business_day_convention"))
    }

    @Test
    fun `the collections it returns cannot be changed`() {
        val snapshot = tanzanian()

        assertFailsWith<UnsupportedOperationException> {
            (snapshot.supportedLanguages() as MutableList<String>).add("fr")
        }
        assertFailsWith<UnsupportedOperationException> {
            (snapshot.weekendDays() as MutableSet<DayOfWeek>).add(DayOfWeek.MONDAY)
        }
    }

    @Test
    fun `an empty weekend is an empty set`() {
        val weekendless =
            PolicyParameterSets.validated("TIER3A").map {
                if (it.parameterKey == RegulatoryParameterCatalog.WEEKEND_DAYS) {
                    it.copy(canonicalValueJson = "[]")
                } else {
                    it
                }
            }

        assertEquals(emptySet(), snapshot(weekendless).weekendDays())
    }

    @Test
    fun `every field of the snapshot is final`() {
        assertTrue(
            PolicySnapshot::class.java.declaredFields.all { Modifier.isFinal(it.modifiers) },
        )
    }

    @Test
    fun `the snapshot is not a data class and has no copy`() {
        val methods = PolicySnapshot::class.java.methods.map { it.name }

        assertFalse(methods.any { it == "copy" || it.startsWith("component") })
    }

    @Test
    fun `every catalogue key has an accessor`() {
        val names =
            views
                .flatMap { it.methods.toList() }
                .filter { it.parameterCount == 0 }
                .map { it.name }
                .toSet()

        assertTrue(RegulatoryParameterCatalog.keys().isNotEmpty())
        RegulatoryParameterCatalog.keys().forEach { key ->
            assertTrue(camel(key) in names, "No accessor named ${camel(key)} for $key.")
        }
    }

    @Test
    fun `each accessor reads its own key and refuses when only that key is absent`() {
        val full = PolicyParameterSets.validated("TIER3A")
        assertTrue(RegulatoryParameterCatalog.keys().isNotEmpty())

        RegulatoryParameterCatalog.keys().forEach { key ->
            val withoutKey = snapshot(full.filter { it.parameterKey != key })
            val view = viewHolding(withoutKey, camel(key))
            val accessor = view.javaClass.getMethod(camel(key))

            val invocation =
                assertFailsWith<InvocationTargetException> { accessor.invoke(view) }
            val refusal = assertIs<ConflictException>(invocation.cause, key)

            assertEquals("regulatory.parameter_missing", refusal.code, key)
            assertTrue(refusal.safeDetail.contains(key), key)
        }
    }

    @Test
    fun `an enum value that is not a constant refuses at load with the key alone`() {
        listOf(
            RegulatoryParameterCatalog.BUSINESS_DAY_CONVENTION to "\"SIDEWAYS\"",
            RegulatoryParameterCatalog.WEEKEND_DAYS to "[\"SIDEWAYS\"]",
            RegulatoryParameterCatalog.MEMBER_IDENTITY_DOCUMENT to "[\"SIDEWAYS\"]",
            RegulatoryParameterCatalog.INDIVIDUAL_REQUIRED_DOCUMENTS to "[\"SIDEWAYS\"]",
            RegulatoryParameterCatalog.ENTITY_REQUIRED_DOCUMENTS to "[\"SIDEWAYS\"]",
            RegulatoryParameterCatalog.ENTITY_REQUIRED_IDENTIFIERS to "[\"SIDEWAYS\"]",
            RegulatoryParameterCatalog.IDENTITY_VERIFICATION_SOURCE to "\"SIDEWAYS\"",
        ).forEach { (key, json) ->
            val refusal =
                assertFailsWith<IllegalStateException> { snapshot(withValue(key, json)) }

            assertEquals("A stored regulatory parameter does not decode: $key.", refusal.message)
            assertFalse(refusal.message.orEmpty().contains("SIDEWAYS"), key)
        }
    }

    @Test
    fun `a stored value of the wrong shape refuses at load with the key alone`() {
        listOf(
            RegulatoryParameterCatalog.MARKET_CURRENCY to "123",
            RegulatoryParameterCatalog.FINANCIAL_YEAR_START to "\"0101\"",
            RegulatoryParameterCatalog.FINANCIAL_YEAR_START to "\"01-13\"",
            RegulatoryParameterCatalog.WEEKEND_DAYS to "\"SATURDAY\"",
        ).forEach { (key, json) -> assertUndecodable(key, withValue(key, json)) }
    }

    @Test
    fun `a stored type that differs from the catalogue's refuses at load with the key alone`() {
        val key = RegulatoryParameterCatalog.MIN_LIQUIDITY_RATIO_PCT
        val retyped =
            PolicyParameterSets.validated("TIER3A").map {
                if (it.parameterKey ==
                    key
                ) {
                    it.copy(valueType = RegulatoryParameterValueType.DECIMAL)
                } else {
                    it
                }
            }

        assertUndecodable(key, retyped)
    }

    @Test
    fun `a value of the wrong runtime type is an internal fault, not a missing parameter`() {
        val wrongType =
            PolicySnapshot(
                uuidV7(),
                uuidV7(),
                1,
                effectiveFrom,
                mapOf(RegulatoryParameterCatalog.MARKET_CURRENCY to "TZS"),
            )

        val fault = assertFailsWith<IllegalStateException> { wrongType.marketCurrency() }

        assertEquals(
            "A stored regulatory parameter does not decode: market_currency.",
            fault.message,
        )
    }

    @Test
    fun `the snapshot exposes no pack, market or licence code`() {
        val names =
            (
                PolicySnapshot::class.java.methods.map { it.name } +
                    PolicySnapshot::class.java.fields.map { it.name }
            ).map { it.lowercase() }

        listOf("packcode", "marketcode", "regulator", "licenceclass").forEach { forbidden ->
            assertTrue(names.none { it.contains(forbidden) }, "A member names $forbidden.")
        }
    }

    @Test
    fun `a stored key the catalogue does not define is ignored`() {
        val withRetired =
            PolicyParameterSets.validated("TIER3A") +
                ValidatedParameter(
                    parameterKey = "retired_key",
                    valueType = RegulatoryParameterValueType.LANGUAGE,
                    canonicalValueJson = "\"en\"",
                    sourceCitation = "ADR 0060 W7",
                )

        assertEquals("en", snapshot(withRetired).defaultLanguage())
    }

    /** The validated TIER3A set with [key] holding [json] as its canonical value. */
    private fun withValue(
        key: String,
        json: String,
    ): List<ValidatedParameter> =
        PolicyParameterSets.validated("TIER3A").map {
            if (it.parameterKey == key) it.copy(canonicalValueJson = json) else it
        }

    /** A set whose [key] does not decode refuses at load with the key alone, and no value. */
    private fun assertUndecodable(
        key: String,
        parameters: List<ValidatedParameter>,
    ) {
        val refusal = assertFailsWith<IllegalStateException> { snapshot(parameters) }

        assertEquals("A stored regulatory parameter does not decode: $key.", refusal.message, key)
    }

    /** The snapshot and its grouped views, which hold the accessors. */
    private val views =
        listOf(
            PolicySnapshot::class.java,
            IdentityPolicy::class.java,
            BylawLimitsPolicy::class.java,
            ShareTermsPolicy::class.java,
            DepositsPolicy::class.java,
            LendingPolicy::class.java,
            ReconciliationPolicy::class.java,
        )

    /** The snapshot itself, or the grouped view of it that declares [accessor]. */
    private fun viewHolding(
        snapshot: PolicySnapshot,
        accessor: String,
    ): Any =
        listOf(
            snapshot,
            snapshot.identity,
            snapshot.bylaws,
            snapshot.shares,
            snapshot.reconciliation,
            snapshot.deposits,
            snapshot.lending,
        ).first { view -> view.javaClass.methods.any { it.name == accessor } }

    private fun camel(key: String): String =
        key
            .split('_')
            .mapIndexed { index, part ->
                if (index == 0) part else part.replaceFirstChar(Char::titlecase)
            }.joinToString("")
}
