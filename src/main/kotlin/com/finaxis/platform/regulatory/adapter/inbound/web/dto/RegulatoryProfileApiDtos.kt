package com.finaxis.platform.regulatory.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonInclude
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.util.UUID

/**
 * The regulatory profile of the caller's tenant (#513, row 18, decision K): the market, the pack
 * bound on the tenant's business date, the version in force, the languages it may present in and
 * its cited parameters. No pending or scheduled change is shown.
 */
data class RegulatoryProfileResponse(
    @field:Schema(description = "The tenant the profile describes.")
    val organisationId: UUID,
    @field:Schema(type = "string", example = "15-03-2027", description = "The tenant's date.")
    val businessDate: LocalDate,
    @field:Schema(description = "The ISO 3166-1 market of the bound pack.", example = "KE")
    val marketCode: String,
    @field:Schema(description = "The bound pack.")
    val pack: RegulatoryProfilePackResponse,
    @field:Schema(description = "The version in force on the business date.")
    val version: RegulatoryProfileVersionResponse,
    @field:Schema(description = "The languages the tenant may present in.", example = "[\"en\"]")
    val supportedLanguages: List<String>,
    @field:Schema(description = "The language the tenant defaults to.", example = "en")
    val defaultLanguage: String,
    @field:Schema(description = "Every stored parameter of the version, by key.")
    val parameters: List<RegulatoryParameterResponse>,
)

/** The bound pack, as the profile shows it. */
data class RegulatoryProfilePackResponse(
    @field:Schema(description = "The pack's code.")
    val code: String,
    @field:Schema(description = "The pack's name.")
    val name: String,
    @field:Schema(description = "The regulator's short code.")
    val regulator: String,
    @field:Schema(description = "The licence class the parameters are checked by.")
    val licenceClass: String,
)

/** The version in force, as the profile shows it. */
data class RegulatoryProfileVersionResponse(
    @field:Schema(description = "The version's id.")
    val id: UUID,
    @field:Schema(description = "The version number, from 1, per pack.")
    val versionNumber: Int,
    @field:Schema(type = "string", example = "01-01-2027")
    val effectiveFrom: LocalDate,
    @field:JsonInclude(JsonInclude.Include.ALWAYS)
    @field:Schema(type = "string", description = "The last day in force, or null when open.")
    val effectiveTo: LocalDate?,
)
