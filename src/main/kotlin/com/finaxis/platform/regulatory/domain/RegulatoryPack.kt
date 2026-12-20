package com.finaxis.platform.regulatory.domain

import java.util.UUID

/**
 * A market pack: a market, a regulator and a licence class, the unit a tenant is bound to
 * (ADR 0060 D1 and D2). Packs are global platform reference data with no tenant. The pack code is
 * `market_code-regulator-licence_class`, and the database refuses a code that disagrees with its
 * parts. Mirrors `regulatory_pack` in `docs/database/regulatory-erd.md`.
 *
 * The regulator and licence class are data, not an enumeration: a new market needs no DDL, so
 * this type holds them as text and the database checks their shape only.
 */
data class RegulatoryPack(
    val id: UUID,
    val packCode: String,
    val marketCode: String,
    val regulator: String,
    val licenceClass: String,
    val name: String,
    val status: RegulatoryPackStatus,
    val rowVersion: Long,
)

/**
 * The lifecycle state of a [RegulatoryPack]. A retired pack accepts no new binding and no new
 * version (ADR 0060 D2). Mirrors `chk_regulatory_pack_status`.
 */
enum class RegulatoryPackStatus {
    /** The pack accepts bindings and versions. */
    ACTIVE,

    /** The pack is closed to new bindings and versions; existing ones keep their history. */
    RETIRED,
}
