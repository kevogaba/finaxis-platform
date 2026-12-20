package com.finaxis.platform

/**
 * The regulatory packs the test fixtures bind tenants to (#512, ADR 0060 W2).
 *
 * [KENYA] is the seeded pack every `KE` test tenant binds to (`V64` seeds it; plan assumption 7).
 * A draft that names it is bound pending, and its approval makes the binding ACTIVE from the
 * tenant's opening business date.
 *
 * A bound fixture tenant moves the seeded packs' current date (>= 2031 today): never propose a
 * version on a seeded pack in a test; use a `PackVersionTestSupport` pack.
 */
object TestRegulatoryPacks {
    /** The seeded Kenyan pack, the one a `KE` test tenant binds to. */
    const val KENYA = "KE-SASRA-NWDT"

    /** The seeded Tanzanian pack, the one a `TZ` test tenant binds to (#513). */
    const val TANZANIA = "TZ-TCDC-TIER3A"
}
