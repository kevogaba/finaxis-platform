package com.finaxis.platform.accounting.application

import com.finaxis.platform.common.audit.AuditCommand
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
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
 */
object AccountingAuditCommands {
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

    /** The id of the journal an approval produced (a UUID). */
    const val JOURNAL_ENTRY_ID = "journalEntryId"

    /** How many lines a draft holds (a count). */
    const val LINE_COUNT = "lineCount"

    /**
     * The length, in characters, of an account's name after the event (#368): typed text, so the
     * row carries how long it is and never what it says.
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

    /**
     * The catalogue code a refused attempt lacked (a `DENIED` row only, #364): a permission code
     * from `V5`'s catalogue, never data a person typed.
     */
    const val PERMISSION_CODE = "permissionCode"

    /** The posting date of a journal (an ISO date). */
    const val POSTING_DATE = "postingDate"

    /** The id of a posting rule (a UUID). */
    const val POSTING_RULE_ID = "postingRuleId"

    /** The length, in characters, of a typed reason; present only when one was given. */
    const val REASON_LENGTH = "reasonLength"

    /**
     * The stable error code a refused attempt was answered with (a `DENIED` row only, #364): a
     * code constant such as `accounting.gl_account_self_approval`, never the detail sentence.
     */
    const val REFUSAL_CODE = "refusalCode"

    /** The system-generated reference of the journal a reversal produced. */
    const val REVERSAL_ENTRY_NUMBER = "reversalEntryNumber"

    /** The id of the journal a reversal produced (a UUID). */
    const val REVERSAL_JOURNAL_ENTRY_ID = "reversalJournalEntryId"

    /** How many balance series a rebuild replaced (a count). */
    const val SERIES_REBUILT = "seriesRebuilt"

    /** The module a posting came from. */
    const val SOURCE_MODULE = "sourceModule"

    /**
     * The posting's idempotency key. An opaque key a product module generates, by contract never a
     * person's text; it lets an auditor group prior-period rows by the posting they were for.
     */
    const val SOURCE_REFERENCE = "sourceReference"

    /** The state an entity is in after the event (an enumeration name). */
    const val STATUS = "status"

    /** Where a reconciliation's tolerance came from (an enumeration name). */
    const val TOLERANCE_SOURCE = "toleranceSource"

    /** The state a transition entered (an enumeration name). */
    const val TO = "to"

    /** The ordinal of a posting-rule version within its rule (a count). */
    const val VERSION_NUMBER = "versionNumber"

    /**
     * Every metadata key an accounting audit row may carry: identifiers, enumerations, dates,
     * counts and lengths. See the table in `docs/architecture/audit-logging.md`.
     */
    val ALLOWED_FACT_KEYS: Set<String> =
        setOf(
            ACCOUNT_CODE,
            ACCOUNT_ID,
            AMENDED_FROM_ROW_VERSION,
            AS_OF_DATE,
            BUILT_FOR_BUSINESS_DATE,
            BUSINESS_DATE,
            CHANGED_FIELDS,
            EFFECTIVE_FROM,
            ENTRY_NUMBER,
            EXTERNAL_REFERENCE_LENGTH,
            FROM,
            FROM_DATE,
            JOURNAL_ENTRY_ID,
            LINE_COUNT,
            NAME_LENGTH,
            NARRATIVE_LENGTH,
            PARENT_ACCOUNT_ID,
            PERIOD_END_OVERRIDDEN,
            PERMISSION_CODE,
            POSTING_DATE,
            POSTING_RULE_ID,
            REASON_LENGTH,
            REFUSAL_CODE,
            REVERSAL_ENTRY_NUMBER,
            REVERSAL_JOURNAL_ENTRY_ID,
            SERIES_REBUILT,
            SOURCE_MODULE,
            SOURCE_REFERENCE,
            STATUS,
            TO,
            TOLERANCE_SOURCE,
            VERSION_NUMBER,
        )

    /**
     * A successful, user-attributed accounting event about [resourceId].
     *
     * [branchId] is the branch the event is about, never the caller's selected branch (ADR 0031).
     * [facts] holds only [ALLOWED_FACT_KEYS]; any other key is an [IllegalArgumentException].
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
    ): AuditCommand {
        val refused = facts.keys - ALLOWED_FACT_KEYS
        require(refused.isEmpty()) {
            "Accounting audit rows hold identifiers, enumerations, dates, counts and lengths " +
                "only (#366); $refused is not on the allow-list in AccountingAuditCommands."
        }
        return AuditCommand(
            actorType = ACTOR_TYPE_USER,
            actorId = actorId.toString(),
            tenantId = organisationId.toString(),
            branchId = branchId?.toString(),
            action = action,
            resourceType = resourceType,
            resourceId = resourceId.toString(),
            outcome = AuditOutcome.SUCCESS,
            severity = severity,
            metadata = facts,
        )
    }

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
        success(
            actorId = SystemActor.ID,
            organisationId = organisationId,
            action = action,
            resourceType = resourceType,
            resourceId = resourceId,
            severity = severity,
            branchId = branchId,
            facts = facts,
        ).copy(actorType = ACTOR_TYPE_SYSTEM)

    /**
     * A **refused** attempt at a controlled accounting act (#364): a self-approval, a break-glass
     * refusal, a missing reason, the system actor where a person must act. Outcome `DENIED`,
     * severity `HIGH`, attributed to whoever attempted it (the actor type follows the id, so a
     * system-actor attempt is recorded as `SYSTEM`). [action] is the attempted act's own audit
     * action, so a search for one finds its refusals beside its successes; [refusalCode] is the
     * stable error code the caller received, never its detail sentence; [permissionCode] is the
     * catalogue code a permission refusal lacked. Everything else is as for [success], including
     * that [facts] holds only [ALLOWED_FACT_KEYS].
     *
     * `LongParameterList` is suppressed for the reason [success] gives: the parameters are the
     * independent facts of one refused attempt (who, which tenant and branch, which act on which
     * record, which code refused it and which permission it lacked), passed by name at the two call
     * sites, `AccountingControls` and `PostingPeriodResolver` (the prior-period break-glass
     * refusal, which has no `ControlAttempt`); a holder type would only move the same list one
     * level out.
     */
    @Suppress("LongParameterList")
    fun denied(
        actorId: UUID,
        organisationId: UUID,
        action: String,
        resourceType: String,
        resourceId: UUID,
        refusalCode: String,
        permissionCode: String? = null,
        branchId: UUID? = null,
    ): AuditCommand {
        val actorType =
            if (SystemActor.isSystemActor(
                    actorId,
                )
            ) {
                ACTOR_TYPE_SYSTEM
            } else {
                ACTOR_TYPE_USER
            }
        return success(
            actorId = actorId,
            organisationId = organisationId,
            action = action,
            resourceType = resourceType,
            resourceId = resourceId,
            severity = AuditSeverity.HIGH,
            branchId = branchId,
            facts =
                mapOf(REFUSAL_CODE to refusalCode) +
                    (permissionCode?.let { mapOf(PERMISSION_CODE to it) } ?: emptyMap()),
        ).copy(actorType = actorType, outcome = AuditOutcome.DENIED)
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

    private const val ACTOR_TYPE_USER = "USER"
    private const val ACTOR_TYPE_SYSTEM = "SYSTEM"
}
