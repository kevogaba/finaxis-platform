package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.classification.ClassificationRequirementsView
import com.finaxis.platform.accounting.application.classification.ClassificationView
import com.finaxis.platform.accounting.application.classification.IncompleteAccount
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountClassification
import com.finaxis.platform.accounting.domain.CashFlowSection
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.ReportingLine
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.util.UUID

private const val STATEMENT_CODE_PATTERN = "^[A-Z][A-Z0-9_]{0,63}$"
private const val MAXIMUM_CLASSIFICATIONS = 50

/** One wanted classification of the set a request replaces the account's with. */
data class ClassificationRequestItem(
    @field:NotNull
    val scheme: ClassificationScheme? = null,
    @field:NotNull
    @field:Pattern(regexp = STATEMENT_CODE_PATTERN)
    val statementCode: String? = null,
    @field:NotNull
    val reportingLineId: UUID? = null,
)

/** The whole set of an account's classifications; an empty list removes them all. */
data class ReplaceClassificationsRequest(
    @field:NotNull
    @field:Size(max = MAXIMUM_CLASSIFICATIONS)
    val classifications: List<@Valid ClassificationRequestItem>? = null,
    @field:Size(max = MAXIMUM_CLASSIFICATIONS)
    @field:Schema(
        description =
            "The reporting_line_id of every classification the account was read with; the set is " +
                "refused if they changed since. Absent: whatever is there is replaced.",
    )
    val expectedReportingLineIds: List<@NotNull UUID>? = null,
)

/** A stored classification. */
data class ClassificationResponse(
    val scheme: ClassificationScheme,
    val statementCode: String,
    val reportingLineId: UUID,
)

/** A stored classification with its line. [inForce] is false for a line of another pack or date. */
data class ClassificationDetailResponse(
    val scheme: ClassificationScheme,
    val statementCode: String,
    val reportingLineId: UUID,
    val lineCode: String,
    val labels: Map<String, String>,
    val inForce: Boolean,
)

/** One line of the tenant's pack's statement or return. */
data class ReportingLineResponse(
    val id: UUID,
    val scheme: ClassificationScheme,
    val statementCode: String,
    val section: CashFlowSection?,
    val lineCode: String,
    val parentLineId: UUID?,
    val sign: Int,
    val sortOrder: Int,
    val labels: Map<String, String>,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
)

/** What the tenant's pack requires; [packBound] is false when it has none in force. */
data class ClassificationRequirementsResponse(
    val packBound: Boolean,
    val requiredSchemes: List<ClassificationScheme>,
)

/** A postable, live account that lacks a line in [missing] schemes. */
data class IncompleteAccountResponse(
    val accountId: UUID,
    val code: String,
    val name: String,
    val accountClass: AccountClass,
    val status: GlAccountStatus,
    val missing: List<ClassificationScheme>,
)

/** The request's items as domain values; validation has refused a null field. */
fun ReplaceClassificationsRequest.toDomain(): List<AccountClassification> =
    requireNotNull(classifications).map {
        AccountClassification(
            scheme = requireNotNull(it.scheme),
            statementCode = requireNotNull(it.statementCode),
            reportingLineId = requireNotNull(it.reportingLineId),
        )
    }

/** Projects a classification onto its public representation. */
fun AccountClassification.toResponse() =
    ClassificationResponse(scheme, statementCode, reportingLineId)

/** Projects a classification and its line. */
fun ClassificationView.toResponse() =
    ClassificationDetailResponse(
        scheme = classification.scheme,
        statementCode = classification.statementCode,
        reportingLineId = classification.reportingLineId,
        lineCode = lineCode,
        labels = labels,
        inForce = inForce,
    )

/** Projects a reporting line. */
fun ReportingLine.toResponse() =
    ReportingLineResponse(
        id = id,
        scheme = scheme,
        statementCode = statementCode,
        section = section,
        lineCode = lineCode,
        parentLineId = parentLineId,
        sign = sign,
        sortOrder = sortOrder,
        labels = labels,
        effectiveFrom = effectiveFrom,
        effectiveTo = effectiveTo,
    )

/** Projects what the pack requires, the schemes in their declared order. */
fun ClassificationRequirementsView.toResponse() =
    ClassificationRequirementsResponse(packBound, requiredSchemes.sortedBy { it.ordinal })

/** Projects an unclassified account. */
fun IncompleteAccount.toResponse() =
    IncompleteAccountResponse(
        accountId = accountId,
        code = code,
        name = name,
        accountClass = accountClass,
        status = status,
        missing = missing.sortedBy { it.ordinal },
    )
