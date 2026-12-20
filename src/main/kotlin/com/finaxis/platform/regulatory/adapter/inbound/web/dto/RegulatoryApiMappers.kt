package com.finaxis.platform.regulatory.adapter.inbound.web.dto

import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.regulatory.application.catalog.CitedValue
import com.finaxis.platform.regulatory.application.catalog.ParameterDifference
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.query.BindingView
import com.finaxis.platform.regulatory.application.query.PackVersionDetail
import com.finaxis.platform.regulatory.application.query.PackVersionDiff
import com.finaxis.platform.regulatory.application.query.RegulatoryProfile
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryParameter

/**
 * The write side of a parameter: the wire value is any JSON value, kept as its own text, so
 * `"12.5000"` stays a string and nothing passes through a `Double` (#513, decision I). Bean
 * Validation has already refused the nulls, so the mapping uses `requireNotNull`, not `!!`.
 */
internal fun RegulatoryParameterRequest.toProposed(codec: ApiJsonCodec): ProposedParameter =
    ProposedParameter(
        parameterKey = requireNotNull(parameterKey),
        valueType = valueType,
        valueJson = codec.mapper.writeValueAsString(requireNotNull(value)),
        sourceCitation = requireNotNull(sourceCitation),
    )

/** A stored parameter, its value read back from its JSON text. */
internal fun RegulatoryParameter.toResponse(codec: ApiJsonCodec): RegulatoryParameterResponse =
    RegulatoryParameterResponse(
        parameterKey = parameterKey,
        valueType = valueType,
        value = codec.mapper.readTree(valueJson),
        sourceCitation = sourceCitation,
    )

/** A pack, with the platform's own fields. */
internal fun RegulatoryPack.toResponse(): RegulatoryPackResponse =
    RegulatoryPackResponse(
        id = id,
        packCode = packCode,
        marketCode = marketCode,
        regulator = regulator,
        licenceClass = licenceClass,
        name = name,
        status = status,
    )

/** A version, without its parameters. */
internal fun RegulatoryPackVersion.toResponse(): RegulatoryPackVersionResponse =
    RegulatoryPackVersionResponse(
        id = id,
        packId = packId,
        versionNumber = versionNumber,
        status = status,
        statusReason = statusReason,
        effectiveFrom = effectiveFrom,
        effectiveTo = effectiveTo,
        changeSummary = changeSummary,
        parameterRevision = parameterRevision,
        contentDigest = contentDigest,
        proposedBy = proposedBy,
        submittedBy = submittedBy,
        submittedAt = submittedAt,
        approvedBy = approvedBy,
        approvedAt = approvedAt,
    )

/** A version with its parameters at their current revision. */
internal fun PackVersionDetail.toResponse(
    codec: ApiJsonCodec,
): RegulatoryPackVersionDetailResponse =
    RegulatoryPackVersionDetailResponse(
        id = version.id,
        packId = version.packId,
        versionNumber = version.versionNumber,
        status = version.status,
        statusReason = version.statusReason,
        effectiveFrom = version.effectiveFrom,
        effectiveTo = version.effectiveTo,
        changeSummary = version.changeSummary,
        parameterRevision = version.parameterRevision,
        contentDigest = version.contentDigest,
        proposedBy = version.proposedBy,
        submittedBy = version.submittedBy,
        submittedAt = version.submittedAt,
        approvedBy = version.approvedBy,
        approvedAt = version.approvedAt,
        parameters = parameters.map { it.toResponse(codec) },
    )

/** One side of a difference: the value read back from its canonical JSON text. */
internal fun CitedValue.toResponse(codec: ApiJsonCodec): CitedValueResponse =
    CitedValueResponse(
        valueType = valueType,
        value = codec.mapper.readTree(canonicalValueJson),
        sourceCitation = sourceCitation,
    )

/** A key that differs, with both of its sides. */
internal fun ParameterDifference.toResponse(codec: ApiJsonCodec): ParameterDifferenceResponse =
    ParameterDifferenceResponse(
        parameterKey = parameterKey,
        kind = kind,
        before = before?.toResponse(codec),
        after = after?.toResponse(codec),
    )

/** A difference between two versions, its keys in order. */
internal fun PackVersionDiff.toResponse(codec: ApiJsonCodec): RegulatoryPackVersionDiffResponse =
    RegulatoryPackVersionDiffResponse(
        versionId = versionId,
        againstVersionId = againstVersionId,
        differences = differences.map { it.toResponse(codec) },
    )

/** A binding, with the pack's code and the decision it was given. */
internal fun BindingView.toResponse(): RegulatoryBindingResponse =
    RegulatoryBindingResponse(
        id = id,
        organisationId = organisationId,
        packId = packId,
        regulatoryPackCode = packCode,
        status = status,
        effectiveFrom = effectiveFrom,
        effectiveTo = effectiveTo,
        requestedBy = requestedBy,
        requestedAt = requestedAt,
        decidedBy = approvedBy,
        decidedAt = decidedAt,
        decisionReason = decisionReason,
    )

/** A tenant's profile: the pack, the version in force and the parameters of that version. */
internal fun RegulatoryProfile.toResponse(codec: ApiJsonCodec): RegulatoryProfileResponse =
    RegulatoryProfileResponse(
        organisationId = organisationId,
        businessDate = businessDate,
        marketCode = pack.marketCode,
        pack =
            RegulatoryProfilePackResponse(
                code = pack.packCode,
                name = pack.name,
                regulator = pack.regulator,
                licenceClass = pack.licenceClass,
            ),
        version =
            RegulatoryProfileVersionResponse(
                id = version.id,
                versionNumber = version.versionNumber,
                effectiveFrom = version.effectiveFrom,
                effectiveTo = version.effectiveTo,
            ),
        supportedLanguages = supportedLanguages,
        defaultLanguage = defaultLanguage,
        parameters = parameters.map { it.toResponse(codec) },
    )
