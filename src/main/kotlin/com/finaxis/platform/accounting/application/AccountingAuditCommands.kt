package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
import java.time.LocalDate
import java.util.UUID

/**
 * The one place accounting builds an audit command, and the reason accounting audit rows hold no
 * free text (#366, ADR 0007).
 *
 * `audit_event` is append-only and kept for at least 2,555 days (`V36`, ADR 0042), and every
 * `audit.view` holder reads it, `IAM_ADMIN` and `PLATFORM_SUPPORT` among them, with no accounting
 * permission. A narrative, a reason or a reference that lands in it therefore cannot be redacted
 * and is shown to people who may not read the ledger. `SensitiveDataRedactor` masks by key name and
 * cannot recognise a sentence, so the guarantee is made here instead, by what this factory cannot
 * express:
 *
 * - there is **no `reason`, `before` or `after` parameter**, so a typed reason, a narrative or a
 *   before/after summary has no field to ride in;
 * - the metadata is [facts], and a key outside [ALLOWED_FACT_KEYS] is refused with an
 *   [IllegalArgumentException]. Keys are code constants and never data, so this fails the first
 *   test that exercises the writer, never a customer's request;
 * - each key's **value** must fit the key's [FactShape] in [FACT_SHAPES] (#386): an identifier, an
 *   enumeration name, an ISO date, a bounded count or a length. A key alone proves nothing about
 *   what it carries, and a sentence in `refusalCode` or a narrative in `sourceReference` would
 *   otherwise pass. A misfit is an [IllegalArgumentException] naming the key and its shape, never
 *   the value, since the value is what must not be echoed;
 * - the action must be one [AccountingAuditActions.ALL] registers, the set the free-text scan
 *   derives its families from, so no action escapes the scan (#386);
 * - nothing here, nor anywhere else in accounting, copies a finished [AuditCommand]
 *   (`AccountingAuditFreeTextRuleTests`): a `copy` could put back the fields this class omits;
 * - typed text is represented by its length only, through [lengthOf]: a `CRITICAL` row with no
 *   reason is still visible as one, and the text stays on the aggregate that owns it (the draft,
 *   the transition log, the period's `status_reason`, the reconciliation run), where accounting
 *   permissions gate it.
 *
 * `AccountingAuditFreeTextRuleTests` makes this the only way in: no other accounting class may
 * construct an `AuditCommand` or call an `AuditService` convenience writer. The classification and
 * the allow-list are documented in `docs/architecture/audit-logging.md` ("Accounting audit rows");
 * widening [ALLOWED_FACT_KEYS] is a reviewed change to that table, to this class and to the test
 * that pins the set.
 *
 * `TooManyFunctions` is suppressed deliberately: one builder per audit outcome plus the length
 * helpers are each a thin entry onto `build`, the single place the allow-list is enforced, and
 * splitting the object would split that.
 */
@Suppress("TooManyFunctions")
object AccountingAuditCommands {
    /** How many accounts a chart-template approval created (a count; #523). */
    const val ACCOUNT_COUNT = "accountCount"

    /** The id of an account (a UUID). */
    const val ACCOUNT_ID = "accountId"

    /** The chart code of an account: a bounded pattern, tenant configuration and not a posting. */
    const val ACCOUNT_CODE = "accountCode"

    /** The row version an amendment was prepared from (a count). */
    const val AMENDED_FROM_ROW_VERSION = "amendedFromRowVersion"

    /** The business date a reconciliation proved (an ISO date). */
    const val AS_OF_DATE = "asOfDate"

    /** The business date a rebuild stamped on the rows it replaced (an ISO date). */
    const val BUILT_FOR_BUSINESS_DATE = "builtForBusinessDate"

    /** The tenant's business date when an authority was exercised (an ISO date). */
    const val BUSINESS_DATE = "businessDate"

    /**
     * Which fields of an account an amendment changed (#368): a list of `GlAccountField` names, a
     * closed vocabulary of constants. It says *that* the name changed and never what it was.
     */
    const val CHANGED_FIELDS = "changedFields"

    /** The id of a fiscal-period close request (a UUID; #379). */
    const val CLOSE_REQUEST_ID = "closeRequestId"

    /**
     * The ISO 4217 code of a reference rate's currency, or of a tolerance override's (#444): a
     * closed vocabulary the JDK validated, the three upper-case letters of an enumeration name.
     */
    const val CURRENCY_CODE = "currencyCode"

    /** The date a posting-rule version takes effect (an ISO date). */
    const val EFFECTIVE_FROM = "effectiveFrom"

    /** The system-generated gapless reference of a journal. */
    const val ENTRY_NUMBER = "entryNumber"

    /** The length, in characters, of a typed external reference; present only when one was. */
    const val EXTERNAL_REFERENCE_LENGTH = "externalReferenceLength"

    /** The state a transition left (an enumeration name). */
    const val FROM = "from"

    /** The first posting date a rebuild covered (an ISO date). */
    const val FROM_DATE = "fromDate"

    /** The last day of a fiscal year or period, or of a report window (an ISO date; #394). */
    const val END_DATE = "endDate"

    /** The id of the fiscal period an act is about (a UUID; #445). */
    const val FISCAL_PERIOD_ID = "fiscalPeriodId"

    /** The id of the fiscal year a period belongs to (a UUID; #394). */
    const val FISCAL_YEAR_ID = "fiscalYearId"

    /** The id of the journal an approval produced (a UUID). */
    const val JOURNAL_ENTRY_ID = "journalEntryId"

    /**
     * How a fiscal year was divided (#394): `CALENDAR_MONTHS`, a `WeekPatternKind` name or
     * `EXPLICIT`, an enumeration name.
     */
    const val LAYOUT = "layout"

    /** How many lines a draft holds (a count). */
    const val LINE_COUNT = "lineCount"

    /** How many account and branch positions a revaluation run considered (a count; #445). */
    const val LINES_CONSIDERED = "linesConsidered"

    /** How many of those needed an adjustment (a count; #445). */
    const val LINES_ADJUSTED = "linesAdjusted"

    /** How many journals a revaluation run posted, one per branch scope adjusted (a count). */
    const val JOURNALS_POSTED = "journalsPosted"

    /**
     * The length, in characters, of an account's name after the event (#368), or of a fiscal year's
     * or period's name (#394): typed text, so the row carries how long it is and never what it
     * says.
     */
    const val NAME_LENGTH = "nameLength"

    /** The length, in characters, of a typed narrative. */
    const val NARRATIVE_LENGTH = "narrativeLength"

    /** The id of the account an account sits under in the chart (a UUID; #368). */
    const val PARENT_ACCOUNT_ID = "parentAccountId"

    /**
     * Whether a fiscal period was closed before its last day, on an explicit override (#363): a
     * flag, never an amount or a reason.
     */
    const val PERIOD_END_OVERRIDDEN = "periodEndOverridden"

    /** How many periods a fiscal year was created with (a count; #394). */
    const val PERIOD_COUNT = "periodCount"

    /** The ordinal of a fiscal period within its year (a count; #394). */
    const val PERIOD_NUMBER = "periodNumber"

    /**
     * The catalogue code a refused attempt lacked (a `DENIED` row only, #364): a permission code
     * from `V5`'s catalogue, never data a person typed.
     */
    const val PERMISSION_CODE = "permissionCode"

    /** The posting date of a journal (an ISO date). */
    const val POSTING_DATE = "postingDate"

    /** The id of a posting rule (a UUID). */
    const val POSTING_RULE_ID = "postingRuleId"

    /** The business date a reference exchange rate is for (an ISO date; #444). Never its value. */
    const val RATE_DATE = "rateDate"

    /** The series a reference exchange rate belongs to, `DAILY` or `CLOSING` (#444). */
    const val RATE_TYPE = "rateType"

    /** The length, in characters, of a typed reason; present only when one was given. */
    const val REASON_LENGTH = "reasonLength"

    /**
     * The stable error code a refused attempt was answered with (a `DENIED` row only, #364): a
     * code constant such as `accounting.gl_account_self_approval`, never the detail sentence.
     */
    const val REFUSAL_CODE = "refusalCode"

    /**
     * The user id of the person who asked for a fiscal period's close (a UUID; #379), or who
     * proposed a reference rate or tolerance (#444), on the rows a second person's decision
     * writes, so the row shows the two people without a join.
     */
    const val REQUESTED_BY = "requestedBy"

    /** The system-generated reference of the journal a reversal produced. */
    const val REVERSAL_ENTRY_NUMBER = "reversalEntryNumber"

    /** The id of the journal a reversal produced (a UUID). */
    const val REVERSAL_JOURNAL_ENTRY_ID = "reversalJournalEntryId"

    /** How many balance series a rebuild replaced (a count). */
    const val SERIES_REBUILT = "seriesRebuilt"

    /**
     * The class of act an authority-limit refusal judged (`JOURNAL_APPROVE`, `JOURNAL_REVERSE`; ADR
     * 0060 W5, #508), an enumeration name, never the amount or the limit it was judged against.
     */
    const val OPERATION_CLASS = "operationClass"

    /** The module a posting came from. */
    const val SOURCE_MODULE = "sourceModule"

    /**
     * The posting's idempotency key. An opaque key a product module generates, by contract never a
     * person's text; it lets an auditor group prior-period rows by the posting they were for.
     */
    const val SOURCE_REFERENCE = "sourceReference"

    /** The first day of a fiscal year or period (an ISO date; #394). */
    const val START_DATE = "startDate"

    /** The state an entity is in after the event (an enumeration name). */
    const val STATUS = "status"

    /** Where a reconciliation's tolerance came from (an enumeration name). */
    const val TOLERANCE_SOURCE = "toleranceSource"

    /** The state a transition entered (an enumeration name). */
    const val TO = "to"

    /** The ordinal of a posting-rule version within its rule (a count). */
    const val VERSION_NUMBER = "versionNumber"

    /**
     * The shape of every metadata value an accounting audit row may carry, by key (#386): the one
     * place the classification in `docs/architecture/audit-logging.md` is enforced. Widening it,
     * by a new key or a looser shape, is a reviewed change to this map, its pinning test and that
     * table.
     */
    val FACT_SHAPES: Map<String, FactShape> =
        mapOf(
            ACCOUNT_CODE to FactShape.ACCOUNT_CODE,
            ACCOUNT_COUNT to FactShape.COUNT,
            ACCOUNT_ID to FactShape.UUID,
            AMENDED_FROM_ROW_VERSION to FactShape.COUNT,
            AS_OF_DATE to FactShape.ISO_DATE,
            BUILT_FOR_BUSINESS_DATE to FactShape.ISO_DATE,
            BUSINESS_DATE to FactShape.ISO_DATE,
            CHANGED_FIELDS to FactShape.ENUMERATION_NAMES,
            CLOSE_REQUEST_ID to FactShape.UUID,
            CURRENCY_CODE to FactShape.ENUMERATION_NAME,
            EFFECTIVE_FROM to FactShape.ISO_DATE,
            END_DATE to FactShape.ISO_DATE,
            ENTRY_NUMBER to FactShape.JOURNAL_NUMBER,
            EXTERNAL_REFERENCE_LENGTH to FactShape.LENGTH,
            FISCAL_PERIOD_ID to FactShape.UUID,
            FISCAL_YEAR_ID to FactShape.UUID,
            FROM to FactShape.ENUMERATION_NAME,
            FROM_DATE to FactShape.ISO_DATE,
            JOURNAL_ENTRY_ID to FactShape.UUID,
            JOURNALS_POSTED to FactShape.COUNT,
            LAYOUT to FactShape.ENUMERATION_NAME,
            LINE_COUNT to FactShape.COUNT,
            LINES_ADJUSTED to FactShape.COUNT,
            LINES_CONSIDERED to FactShape.COUNT,
            NAME_LENGTH to FactShape.LENGTH,
            NARRATIVE_LENGTH to FactShape.LENGTH,
            OPERATION_CLASS to FactShape.ENUMERATION_NAME,
            PARENT_ACCOUNT_ID to FactShape.UUID,
            PERIOD_COUNT to FactShape.COUNT,
            PERIOD_END_OVERRIDDEN to FactShape.FLAG,
            PERIOD_NUMBER to FactShape.COUNT,
            PERMISSION_CODE to FactShape.CODE,
            POSTING_DATE to FactShape.ISO_DATE,
            POSTING_RULE_ID to FactShape.UUID,
            RATE_DATE to FactShape.ISO_DATE,
            RATE_TYPE to FactShape.ENUMERATION_NAME,
            REASON_LENGTH to FactShape.LENGTH,
            REFUSAL_CODE to FactShape.CODE,
            REQUESTED_BY to FactShape.UUID,
            REVERSAL_ENTRY_NUMBER to FactShape.JOURNAL_NUMBER,
            REVERSAL_JOURNAL_ENTRY_ID to FactShape.UUID,
            SERIES_REBUILT to FactShape.COUNT,
            SOURCE_MODULE to FactShape.SOURCE_MODULE,
            SOURCE_REFERENCE to FactShape.SOURCE_REFERENCE,
            START_DATE to FactShape.ISO_DATE,
            STATUS to FactShape.ENUMERATION_NAME,
            TO to FactShape.ENUMERATION_NAME,
            TOLERANCE_SOURCE to FactShape.ENUMERATION_NAME,
            VERSION_NUMBER to FactShape.COUNT,
        )

    /**
     * Every metadata key an accounting audit row may carry: identifiers, enumerations, dates,
     * counts and lengths, the keys of [FACT_SHAPES]. See the table in
     * `docs/architecture/audit-logging.md`.
     */
    val ALLOWED_FACT_KEYS: Set<String> = FACT_SHAPES.keys

    /**
     * A successful, user-attributed accounting event about [resourceId].
     *
     * [branchId] is the branch the event is about, never the caller's selected branch (ADR 0031).
     * [facts] holds only [ALLOWED_FACT_KEYS], each value of its key's [FactShape], and [action] is
     * one [AccountingAuditActions.ALL] registers; anything else is an [IllegalArgumentException].
     * The command carries no `reason`, no before or after summary and no subject user.
     *
     * `LongParameterList` is suppressed deliberately: the eight parameters are the eight
     * independent facts of one audit event (who, which tenant and branch, what, which record, how
     * severe, and the allow-listed facts). Grouping them in a holder type would only move the same
     * list one level out, and the writers pass them by name, which keeps each call site readable.
     */
    @Suppress("LongParameterList")
    fun success(
        actorId: UUID,
        organisationId: UUID,
        action: String,
        resourceType: String,
        resourceId: UUID,
        severity: AuditSeverity,
        branchId: UUID? = null,
        facts: Map<String, Any?> = emptyMap(),
    ): AuditCommand =
        build(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId,
            organisationId = organisationId,
            action = action,
            resourceType = resourceType,
            resourceId = resourceId,
            outcome = AuditOutcome.SUCCESS,
            severity = severity,
            branchId = branchId,
            facts = facts,
        )

    /**
     * A **failed** attempt at an accounting act that was authorised and valid but could not be
     * carried out: a trial-balance export over its row cap (ADR 0051, as `audit.export` records
     * its own, ADR 0039). Outcome `FAILURE`, user-attributed, [facts] as for [success]. Written
     * with `AuditService.recordIndependently`, so the refusal that follows cannot drop it.
     *
     * `LongParameterList` is suppressed for the reason [success] gives.
     */
    @Suppress("LongParameterList")
    fun failure(
        actorId: UUID,
        organisationId: UUID,
        action: String,
        resourceType: String,
        resourceId: UUID,
        severity: AuditSeverity,
        branchId: UUID? = null,
        facts: Map<String, Any?> = emptyMap(),
    ): AuditCommand =
        build(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId,
            organisationId = organisationId,
            action = action,
            resourceType = resourceType,
            resourceId = resourceId,
            outcome = AuditOutcome.FAILURE,
            severity = severity,
            branchId = branchId,
            facts = facts,
        )

    /**
     * A successful accounting event the platform itself caused, with no person behind it: a
     * scheduled reconciliation. The actor is [SystemActor] and the actor type `SYSTEM`, which is
     * what `audit_event` records for it. Everything else is as for [success], including that
     * [facts] holds only [ALLOWED_FACT_KEYS].
     *
     * `LongParameterList` is suppressed for the reason [success] gives: these are [success]'s
     * independent facts of one event, less the actor, which is always [SystemActor].
     */
    @Suppress("LongParameterList")
    fun system(
        organisationId: UUID,
        action: String,
        resourceType: String,
        resourceId: UUID,
        severity: AuditSeverity,
        branchId: UUID? = null,
        facts: Map<String, Any?> = emptyMap(),
    ): AuditCommand =
        build(
            actorType = ACTOR_TYPE_SYSTEM,
            actorId = SystemActor.ID,
            organisationId = organisationId,
            action = action,
            resourceType = resourceType,
            resourceId = resourceId,
            outcome = AuditOutcome.SUCCESS,
            severity = severity,
            branchId = branchId,
            facts = facts,
        )

    /**
     * A **refused** attempt at a controlled accounting act (#364): a self-approval, a break-glass
     * refusal, a missing reason, the system actor where a person must act. Outcome `DENIED`,
     * severity `HIGH`, attributed to whoever attempted it (the actor type follows the id, so a
     * system-actor attempt is recorded as `SYSTEM`). [action] is the attempted act's own audit
     * action, so a search for one finds its refusals beside its successes; [refusalCode] is the
     * stable error code the caller received, never its detail sentence; [permissionCode] is the
     * catalogue code a permission refusal lacked; [resourceId] is null only when the refused act
     * would have created the record, so none exists yet (a draft refused for a blank title, #389).
     * [facts] carries any further allow-listed fact the refusal names (an authority limit's
     * `operationClass`, #508), under the same shape rules. Everything else is as for [success],
     * including that the codes must fit [FactShape.CODE].
     *
     * `LongParameterList` is suppressed for the reason [success] gives: the parameters are the
     * independent facts of one refused attempt (who, which tenant and branch, which act on which
     * record, which code refused it and which permission it lacked), passed by name at its one
     * call site, `AccountingControls`; a holder type would only move the same list one level out.
     */
    @Suppress("LongParameterList")
    fun denied(
        actorId: UUID,
        organisationId: UUID,
        action: String,
        resourceType: String,
        resourceId: UUID?,
        refusalCode: String,
        permissionCode: String? = null,
        branchId: UUID? = null,
        facts: Map<String, Any?> = emptyMap(),
    ): AuditCommand {
        // A caller's fact may add a key, never overwrite the refusal code or the permission.
        require(REFUSAL_CODE !in facts && PERMISSION_CODE !in facts) {
            "a denied audit fact may not restate the refusal code or the permission code"
        }
        return build(
            actorType =
                if (SystemActor.isSystemActor(
                        actorId,
                    )
                ) {
                    ACTOR_TYPE_SYSTEM
                } else {
                    ACTOR_TYPE_USER
                },
            actorId = actorId,
            organisationId = organisationId,
            action = action,
            resourceType = resourceType,
            resourceId = resourceId,
            outcome = AuditOutcome.DENIED,
            severity = AuditSeverity.HIGH,
            branchId = branchId,
            facts =
                mapOf(REFUSAL_CODE to refusalCode) +
                    permissionCode?.let { mapOf(PERMISSION_CODE to it) }.orEmpty() +
                    facts,
        )
    }

    /**
     * The fact that typed text of the given length exists, under [key] (one of the `...Length`
     * keys), or nothing when [text] is null: the row shows a reason was given and how long it was,
     * and never what it said. Counted in characters (code points), as the column constraints are.
     */
    fun lengthOf(
        key: String,
        text: String?,
    ): Map<String, Any?> =
        if (text == null) emptyMap() else mapOf(key to text.codePointCount(0, text.length))

    /** [lengthOf] for a typed reason. */
    fun reasonLength(reason: String?): Map<String, Any?> = lengthOf(REASON_LENGTH, reason)

    /**
     * The one constructor call: every public builder ends here, so the action and every fact are
     * checked in one place and no builder needs to `copy` a finished command.
     */
    @Suppress("LongParameterList")
    private fun build(
        actorType: String,
        actorId: UUID,
        organisationId: UUID,
        action: String,
        resourceType: String,
        resourceId: UUID?,
        outcome: AuditOutcome,
        severity: AuditSeverity,
        branchId: UUID?,
        facts: Map<String, Any?>,
    ): AuditCommand {
        require(action in AccountingAuditActions.ALL) {
            "Accounting audit action '$action' is not registered in AccountingAuditActions.ALL, " +
                "which the free-text scan derives its families from (#386)."
        }
        requireShapedFacts(facts)
        return AuditCommand(
            actorType = actorType,
            actorId = actorId.toString(),
            tenantId = organisationId.toString(),
            branchId = branchId?.toString(),
            action = action,
            resourceType = resourceType,
            resourceId = resourceId?.toString(),
            outcome = outcome,
            severity = severity,
            metadata = facts,
        )
    }

    private fun requireShapedFacts(facts: Map<String, Any?>) {
        val refused = facts.keys - ALLOWED_FACT_KEYS
        require(refused.isEmpty()) {
            "Accounting audit rows hold identifiers, enumerations, dates, counts and lengths " +
                "only (#366); $refused is not on the allow-list in AccountingAuditCommands."
        }
        facts.forEach { (key, value) ->
            val shape = FACT_SHAPES.getValue(key)
            // The message names the key and the shape and never the value: the value is the
            // very thing that may be free text, and an exception message reaches logs.
            require(value == null || shape.fits(value)) {
                "Accounting audit fact '$key' must be ${shape.description}; the value given " +
                    "does not fit (#386)."
            }
        }
    }

    /**
     * What a metadata value may look like (#386). Each is either an **identifier** (a UUID or a
     * bounded, whitespace-free code), an **enumeration** (constant names, or a flag), an
     * **ISO date**, a **count** or a **length**: never a value that can hold a sentence. A null
     * value fits every shape, since it carries nothing.
     */
    enum class FactShape(
        /** How the shape reads in a refusal message. */
        val description: String,
    ) {
        /** An identifier: a UUID, as text or as a [java.util.UUID]. */
        UUID("a UUID") {
            override fun fits(value: Any): Boolean =
                value is java.util.UUID || (value is String && CANONICAL_UUID.matches(value))
        },

        /**
         * An identifier: a chart code, `chk_gl_account_code`'s pattern. It proves the value is 1-32
         * characters of `A-Z a-z 0-9 . _ -` with no space; it does NOT prove the code is free of
         * words. A code is tenant configuration chosen by an administrator, so `RENT.PAYABLE` is
         * admitted; a code is never a place for a narrative.
         */
        ACCOUNT_CODE("an account code (1-32 of A-Z a-z 0-9 . _ -)") {
            override fun fits(value: Any): Boolean =
                value is String && ACCOUNT_CODE_PATTERN.matches(value)
        },

        /** An identifier: the gapless journal number, a positive whole number as text. */
        JOURNAL_NUMBER("a journal number (a positive whole number)") {
            override fun fits(value: Any): Boolean =
                value is String && JOURNAL_NUMBER_PATTERN.matches(value)
        },

        /** An identifier: a stable error or permission code, lower-case words joined by dots. */
        CODE("a code (lower-case words of a-z 0-9 _ joined by dots, at most 100 characters)") {
            override fun fits(value: Any): Boolean =
                value is String && value.length <= MAXIMUM_CODE && CODE_PATTERN.matches(value)
        },

        /** An identifier: a posting's source module, `chk_posting_request_source_module`'s. */
        SOURCE_MODULE("a source module (a-z then up to 63 of a-z 0-9 _)") {
            override fun fits(value: Any): Boolean =
                value is String && SOURCE_MODULE_PATTERN.matches(value)
        },

        /**
         * An identifier: a posting's idempotency key, caller-supplied and opaque, bounded as
         * `chk_posting_request_source_reference` bounds it: 1-200 characters (code points), not
         * blank, and with no ISO control character and no format (`Cf`) character, so no zero-width
         * character can hide text. Ordinary spaces are allowed, because the posting contract
         * admits them (`INV 2026/001`). It is bounded by the column and is NOT proven to be free of
         * words: a product module must never put a narrative in its idempotency key.
         */
        SOURCE_REFERENCE("a source reference (1-200 characters, no control or format character)") {
            override fun fits(value: Any): Boolean =
                value is String &&
                    value.isNotBlank() &&
                    value.codePointCount(0, value.length) in 1..MAXIMUM_SOURCE_REFERENCE &&
                    value.codePoints().noneMatch {
                        Character.isISOControl(it) || Character.getType(it) == FORMAT_TYPE
                    }
        },

        /** An enumeration: one constant's name, upper case. */
        ENUMERATION_NAME("an enumeration name (A-Z then up to 63 of A-Z 0-9 _)") {
            override fun fits(value: Any): Boolean = value is String && ENUMERATION.matches(value)
        },

        /** An enumeration: a list of constant names from a closed vocabulary. */
        ENUMERATION_NAMES("a list of enumeration names") {
            override fun fits(value: Any): Boolean =
                value is List<*> &&
                    value.size <= MAXIMUM_NAMES &&
                    value.all { it is String && ENUMERATION.matches(it) }
        },

        /** An enumeration of two values: a flag. */
        FLAG("a flag (true or false)") {
            override fun fits(value: Any): Boolean = value is Boolean
        },

        /** An ISO-8601 calendar date as `LocalDate.toString` writes it (`2026-08-31`). */
        ISO_DATE("an ISO date (yyyy-MM-dd)") {
            override fun fits(value: Any): Boolean =
                value is String &&
                    ISO_DATE_PATTERN.matches(value) &&
                    runCatching { LocalDate.parse(value) }.isSuccess
        },

        /**
         * A count: a whole number from zero to [Int.MAX_VALUE] as a number, or a string of 1-18
         * decimal digits, the form `seriesRebuilt` has always been stored in. A digit string
         * cannot carry words.
         */
        COUNT("a count (a whole number from 0, or 1-18 decimal digits)") {
            override fun fits(value: Any): Boolean =
                isBoundedWholeNumber(value) || (value is String && DIGITS.matches(value))
        },

        /** The length of typed text in characters: as [COUNT], under its own name. */
        LENGTH("a length (a whole number from 0)") {
            override fun fits(value: Any): Boolean = isBoundedWholeNumber(value)
        },
        ;

        /** Whether [value], which is not null, fits this shape. */
        abstract fun fits(value: Any): Boolean
    }

    private fun isBoundedWholeNumber(value: Any): Boolean =
        when (value) {
            is Int -> value >= 0
            is Long -> value in 0..Int.MAX_VALUE.toLong()
            is Short -> value >= 0
            else -> false
        }

    private const val ACTOR_TYPE_USER = "USER"
    private const val ACTOR_TYPE_SYSTEM = "SYSTEM"
    private const val MAXIMUM_CODE = 100
    private const val MAXIMUM_SOURCE_REFERENCE = 200
    private const val MAXIMUM_NAMES = 64
    private val CANONICAL_UUID =
        Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val ACCOUNT_CODE_PATTERN = Regex("^[A-Za-z0-9._-]{1,32}$")
    private val JOURNAL_NUMBER_PATTERN = Regex("^[1-9][0-9]{0,18}$")
    private val CODE_PATTERN = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*$")
    private val SOURCE_MODULE_PATTERN = Regex("^[a-z][a-z0-9_]{0,63}$")
    private val DIGITS = Regex("^[0-9]{1,18}$")
    private val FORMAT_TYPE = Character.FORMAT.toInt()
    private val ENUMERATION = Regex("^[A-Z][A-Z0-9_]{0,63}$")
    private val ISO_DATE_PATTERN = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")
}
