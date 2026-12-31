package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.AUTHORITY_LIMITS_REQUIRED
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.BUSINESS_DAY_CONVENTION
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.FINANCIAL_YEAR_START
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.MARKET_CURRENCY
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.MARKET_TIMEZONE
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog.MEMBER_IDENTITY_DOCUMENT
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The catalogue against `docs/database/regulatory-erd.md`'s "The keys" table (#506). The ERD is the
 * design authority; these tests fail when the two drift apart.
 */
class RegulatoryParameterCatalogConsistencyTests {
    /** One row of the ERD table: key, type, list flag, unit and the four pack cells. */
    private data class ErdRow(
        val key: String,
        val type: String,
        val list: Boolean,
        val unit: String,
        val cells: Map<String, String>,
    )

    private fun erdRows(): List<ErdRow> {
        val lines = File(ERD_PATH).readLines()
        val start = lines.indexOf("### The keys")
        val end = lines.indexOfFirst { it.startsWith("Where a row says") }
        return lines.subList(start, end).filter { it.startsWith("| `") }.map { row ->
            val cells =
                row
                    .split("|")
                    .drop(1)
                    .dropLast(1)
                    .map { it.trim() }
            val type = cells[1].replace("`", "")
            ErdRow(
                key = cells[0].replace("`", ""),
                type = type.substringBefore(' '),
                list = type.contains(" list"),
                unit = cells[2].replace("`", "").substringBefore(" ("),
                cells = PACKS.zip(cells.subList(3, 7)).toMap(),
            )
        }
    }

    /** A pack's cell names the value as VERIFIED (not UNVERIFIED) or as the owner's sign-off. */
    private fun isEligible(cell: String): Boolean =
        Regex("(?<!UN)VERIFIED").containsMatchIn(cell) || cell.contains("(owner, W7)")

    @Test
    fun `the catalogue has the forty keys of the ERD's table`() {
        assertEquals(65, erdRows().size)
        assertEquals(erdRows().map { it.key }.toSet(), RegulatoryParameterCatalog.keys())
    }

    @Test
    fun `the catalogue matches the ERD's v1 table in type, list flag and unit`() {
        val erd = erdRows().associateBy { it.key }
        RegulatoryParameterCatalog.definitions.forEach { definition ->
            val row = erd.getValue(definition.key)
            assertEquals(row.type, definition.valueType.name, "${definition.key} type")
            assertEquals(row.list, definition.list, "${definition.key} list flag")
            assertEquals(row.unit, definition.unit, "${definition.key} unit")
        }
    }

    @Test
    fun `a key is required only where the ERD marks its value VERIFIED or owner-signed`() {
        val erd = erdRows().associateBy { it.key }
        RegulatoryParameterCatalog.definitions.forEach { definition ->
            val eligible =
                erd
                    .getValue(definition.key)
                    .cells
                    .filterValues(::isEligible)
                    .keys
                    .map { packToLicence(it) }
                    .toSet()
            assertEquals(eligible, definition.requiredFor, definition.key)
        }
    }

    @Test
    fun `the identity currency and time zone are required by every licence class`() {
        listOf(MARKET_CURRENCY, MARKET_TIMEZONE).forEach { key ->
            assertEquals(RegulatoryLicenceClasses.ALL, definition(key).requiredFor, key)
        }
    }

    @Test
    fun `prudential keys accept instrument citations only`() {
        RegulatoryParameterCatalog.definitions
            .filter {
                it.valueType == RegulatoryParameterValueType.PERCENT ||
                    it.valueType == RegulatoryParameterValueType.MONEY
            }.forEach { assertEquals(setOf(CitationForm.INSTRUMENT), it.citationForms, it.key) }
    }

    @Test
    fun `a fixed date, currency, zone or by-law limit accepts instrument citations only`() {
        listOf(
            FINANCIAL_YEAR_START,
            MARKET_CURRENCY,
            MARKET_TIMEZONE,
            RegulatoryParameterCatalog.MAX_EXIT_NOTICE_DAYS,
            RegulatoryParameterCatalog.MIN_DORMANCY_MONTHS,
        ).forEach {
            assertEquals(setOf(CitationForm.INSTRUMENT), definition(it).citationForms, it)
        }
    }

    @Test
    fun `a decision-only key refuses an instrument and a either-form key accepts both`() {
        listOf(
            RegulatoryParameterCatalog.SUPPORTED_LANGUAGES,
            RegulatoryParameterCatalog.DEFAULT_LANGUAGE,
            BUSINESS_DAY_CONVENTION,
            RegulatoryParameterCatalog.WEEKEND_DAYS,
        ).forEach { assertEquals(setOf(CitationForm.DECISION), definition(it).citationForms, it) }
        listOf(
            MEMBER_IDENTITY_DOCUMENT,
            AUTHORITY_LIMITS_REQUIRED,
            RegulatoryParameterCatalog.SHARE_REFUND_ALLOWED,
            RegulatoryParameterCatalog.COMPULSORY_SHARES_SEIZABLE,
            RegulatoryParameterCatalog.SHARE_TERMS_INCREASE_REQUIRES_APPROVAL,
            RegulatoryParameterCatalog.SHARE_TRANSFER_ALLOWED,
            RegulatoryParameterCatalog.SHARE_TRANSFER_MIN_HOLDING_MONTHS,
            RegulatoryParameterCatalog.SHARE_OFFSET_NOTICE_DAYS,
            RegulatoryParameterCatalog.DIVIDEND_ALLOWED_BASES,
            RegulatoryParameterCatalog.SHARE_BUILDUP_MONTHS,
            RegulatoryParameterCatalog.DIVIDEND_REQUIRES_REGULATOR_APPROVAL,
            RegulatoryParameterCatalog.RECONCILIATION_RESOLVE_DAYS,
            RegulatoryParameterCatalog.RECONCILIATION_ESCALATE_DAYS,
            RegulatoryParameterCatalog.DEPOSIT_PRODUCT_TYPES_ALLOWED,
            RegulatoryParameterCatalog.MEMBER_TO_MEMBER_TRANSFER_ALLOWED,
            RegulatoryParameterCatalog.LOAN_COMMITTEE_REQUIRED,
            RegulatoryParameterCatalog.LOAN_MAX_TERM_MONTHS,
            RegulatoryParameterCatalog.LOAN_PREPAYMENT_CHARGE_ALLOWED,
            RegulatoryParameterCatalog.LOAN_SECURITY_RULE,
            RegulatoryParameterCatalog.LOAN_PRODUCT_NEEDS_AUTHORITY,
            RegulatoryParameterCatalog.DELINQUENT_INTEREST_CAPPED,
            RegulatoryParameterCatalog.LOAN_DELINQUENT_AFTER_DAYS,
            RegulatoryParameterCatalog.LOAN_APPLICATION_REQUIRED_FIELDS,
            RegulatoryParameterCatalog.LOAN_DECISION_DAYS,
            RegulatoryParameterCatalog.LOAN_REFUSED_WHILE_IN_DEFAULT,
        ).forEach {
            assertEquals(
                setOf(CitationForm.INSTRUMENT, CitationForm.DECISION),
                definition(it).citationForms,
                it,
            )
        }
    }

    @Test
    fun `every key names its epic, and the keys are unique and snake case`() {
        val keys = RegulatoryParameterCatalog.definitions.map { it.key }
        assertEquals(keys.size, keys.distinct().size, "keys are unique")
        assertTrue(keys.all { Regex("[a-z][a-z0-9_]{1,63}").matches(it) }, "keys are snake case")
        val later =
            RegulatoryParameterCatalog.definitions
                .filterNot { it.owningEpic == "E0" }
                .associate { it.key to it.owningEpic }
        assertEquals(
            mapOf(
                RegulatoryParameterCatalog.REQUIRED_CLASSIFICATION_SCHEMES to "E1",
                RegulatoryParameterCatalog.RESERVE_TRANSFER_MIN_OF_SURPLUS to "E1",
                RegulatoryParameterCatalog.IDENTITY_VERIFICATION_SOURCE to "E2",
                RegulatoryParameterCatalog.MEMBER_TAX_IDENTIFIER_REQUIRED to "E2",
                RegulatoryParameterCatalog.INDIVIDUAL_REQUIRED_DOCUMENTS to "E2",
                RegulatoryParameterCatalog.ENTITY_REQUIRED_DOCUMENTS to "E2",
                RegulatoryParameterCatalog.ENTITY_REQUIRED_IDENTIFIERS to "E2",
                RegulatoryParameterCatalog.KYC_REFRESH_MONTHS to "E2",
                RegulatoryParameterCatalog.DATA_SUBJECT_RESPONSE_DAYS to "E2",
                RegulatoryParameterCatalog.MAX_EXIT_NOTICE_DAYS to "E2",
                RegulatoryParameterCatalog.MIN_DORMANCY_MONTHS to "E2",
                RegulatoryParameterCatalog.SHARE_REFUND_ALLOWED to "E3",
                RegulatoryParameterCatalog.COMPULSORY_SHARES_SEIZABLE to "E3",
                RegulatoryParameterCatalog.SHARE_TERMS_INCREASE_REQUIRES_APPROVAL to "E3",
                RegulatoryParameterCatalog.MAX_SHARE_OWNERSHIP_PERCENT to "E3",
                RegulatoryParameterCatalog.SHARE_TRANSFER_ALLOWED to "E3",
                RegulatoryParameterCatalog.SHARE_TRANSFER_MIN_HOLDING_MONTHS to "E3",
                RegulatoryParameterCatalog.SHARE_OFFSET_NOTICE_DAYS to "E3",
                RegulatoryParameterCatalog.DIVIDEND_ALLOWED_BASES to "E3",
                RegulatoryParameterCatalog.SHARE_BUILDUP_INITIAL_PERCENT to "E3",
                RegulatoryParameterCatalog.SHARE_BUILDUP_MONTHS to "E3",
                RegulatoryParameterCatalog.DIVIDEND_REQUIRES_REGULATOR_APPROVAL to "E3",
                RegulatoryParameterCatalog.DIVIDEND_WITHHOLDING_TAX_PERCENT to "E3",
                RegulatoryParameterCatalog.RECONCILIATION_RESOLVE_DAYS to "E4",
                RegulatoryParameterCatalog.RECONCILIATION_ESCALATE_DAYS to "E4",
                RegulatoryParameterCatalog.DEPOSIT_PRODUCT_TYPES_ALLOWED to "E5",
                RegulatoryParameterCatalog.MEMBER_TO_MEMBER_TRANSFER_ALLOWED to "E5",
                RegulatoryParameterCatalog.INTEREST_WITHHOLDING_TAX_PERCENT to "E5",
                RegulatoryParameterCatalog.SAVINGS_DORMANCY_MONTHS to "E5",
                RegulatoryParameterCatalog.UNCLAIMED_AFTER_MONTHS to "E5",
                RegulatoryParameterCatalog.UNCLAIMED_AFTER_MONTHS_RENEWING_TERM to "E5",
                RegulatoryParameterCatalog.UNCLAIMED_DESTINATION to "E5",
                RegulatoryParameterCatalog.UNCLAIMED_NOTICE_DAYS to "E5",
                RegulatoryParameterCatalog.UNCLAIMED_NEEDS_GENERAL_MEETING to "E5",
                RegulatoryParameterCatalog.DEPOSIT_REFUND_MAX_DAYS to "E5",
                RegulatoryParameterCatalog.DEPOSIT_OFFSET_NOTICE_DAYS to "E5",
            ) + LENDING_KEYS.associateWith { "E6" },
            later,
        )
    }

    @Test
    fun `every definition is internally valid and constructs again from its own fields`() {
        // The definitions are built when the catalogue is first used; copying each one runs its
        // constructor's checks a second time on the same values.
        RegulatoryParameterCatalog.definitions.forEach { it.copy() }
    }

    private fun definition(key: String) = RegulatoryParameterCatalog.definition(key)!!

    /** The licence class of an ERD pack column (TZ A, TZ B, DT, NWDT). */
    private fun packToLicence(pack: String): String =
        when (pack) {
            "TZ A" -> RegulatoryLicenceClasses.TIER3A
            "TZ B" -> RegulatoryLicenceClasses.TIER3B
            "DT" -> RegulatoryLicenceClasses.DT
            "NWDT" -> RegulatoryLicenceClasses.NWDT
            else -> error("unknown pack column: $pack")
        }

    private companion object {
        val LENDING_KEYS =
            setOf(
                RegulatoryParameterCatalog.LOAN_COMMITTEE_REQUIRED,
                RegulatoryParameterCatalog.LOAN_MAX_TERM_MONTHS,
                RegulatoryParameterCatalog.LOAN_PREPAYMENT_CHARGE_ALLOWED,
                RegulatoryParameterCatalog.LOAN_SECURITY_RULE,
                RegulatoryParameterCatalog.LOAN_PRODUCT_NEEDS_AUTHORITY,
                RegulatoryParameterCatalog.DELINQUENT_INTEREST_CAPPED,
                RegulatoryParameterCatalog.LOAN_DELINQUENT_AFTER_DAYS,
                RegulatoryParameterCatalog.LOAN_APPLICATION_REQUIRED_FIELDS,
                RegulatoryParameterCatalog.LOAN_DECISION_DAYS,
                RegulatoryParameterCatalog.LOAN_REFUSED_WHILE_IN_DEFAULT,
                RegulatoryParameterCatalog.SINGLE_BORROWER_SECURED_PERCENT,
                RegulatoryParameterCatalog.SINGLE_BORROWER_OTHER_PERCENT,
            )
        const val ERD_PATH = "docs/database/regulatory-erd.md"
        val PACKS = listOf("TZ A", "TZ B", "DT", "NWDT")
    }
}
