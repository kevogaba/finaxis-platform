package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.ChartTemplate
import com.finaxis.platform.accounting.domain.ChartTemplateAccount
import com.finaxis.platform.accounting.domain.ChartTemplateAdoption
import com.finaxis.platform.accounting.domain.ChartTemplateAdoptionStatus
import com.finaxis.platform.accounting.domain.ChartTemplateStatus
import com.finaxis.platform.accounting.domain.ClassificationScheme
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.web.api.ActorRefResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

private const val MAXIMUM_LANGUAGE = 16

/** A request to adopt a template in one language. */
data class RequestChartTemplateAdoptionRequest(
    @field:NotNull
    val chartTemplateId: UUID? = null,
    @field:NotBlank
    @field:Size(max = MAXIMUM_LANGUAGE)
    val languageCode: String? = null,
)

/** Why a request is rejected. */
data class ChartTemplateAdoptionReasonRequest(
    val reason: String? = null,
)

/** A template a pack offers. */
data class ChartTemplateResponse(
    val id: UUID,
    val packId: UUID,
    val code: String,
    val versionNumber: Int,
    val name: String,
    val status: ChartTemplateStatus,
    val effectiveFrom: LocalDate,
)

/** One account of a template; [names] is keyed by language code. */
data class ChartTemplateAccountResponse(
    val accountCode: String,
    val parentCode: String?,
    val accountClass: AccountClass,
    val usage: AccountUsage,
    val isContraAccount: Boolean,
    val manualPostingAllowed: Boolean,
    val isMonetary: Boolean,
    val controlSubledgerKind: ControlSubledgerKind?,
    val designation: GlAccountDesignation?,
    val balanceWatch: BalanceWatchKind?,
    val names: Map<String, String>,
    val classifications: Map<ClassificationScheme, Map<String, String>>,
    val sortOrder: Int,
)

/** A tenant's request to adopt a template. [accountCount] is set only when approved. */
data class ChartTemplateAdoptionResponse(
    val id: UUID,
    val chartTemplateId: UUID,
    val languageCode: String,
    val status: ChartTemplateAdoptionStatus,
    val accountCount: Int?,
    val statusReason: String?,
    val createdBy: UUID,
    val createdAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** Projects a template. */
fun ChartTemplate.toResponse() =
    ChartTemplateResponse(id, packId, code, versionNumber, name, status, effectiveFrom)

/** Projects a template account. */
fun ChartTemplateAccount.toResponse() =
    ChartTemplateAccountResponse(
        accountCode = accountCode,
        parentCode = parentCode,
        accountClass = accountClass,
        usage = usage,
        isContraAccount = isContraAccount,
        manualPostingAllowed = manualPostingAllowed,
        isMonetary = isMonetary,
        controlSubledgerKind = controlSubledgerKind,
        designation = designation,
        balanceWatch = balanceWatch,
        names = names,
        classifications = classifications,
        sortOrder = sortOrder,
    )

/** Projects an adoption. */
fun ChartTemplateAdoption.toResponse(people: Map<UUID, ActorRef>? = null) =
    ChartTemplateAdoptionResponse(
        id = id,
        chartTemplateId = chartTemplateId,
        languageCode = languageCode,
        status = status,
        accountCount = accountCount,
        statusReason = statusReason,
        createdBy = createdBy,
        createdAt = createdAt,
        decidedBy = decidedBy,
        decidedAt = decidedAt,
        people = people?.namesOf(personIds()),
    )

/** Whom this record names by id. */
internal fun ChartTemplateAdoption.personIds() = listOf(createdBy, decidedBy)
