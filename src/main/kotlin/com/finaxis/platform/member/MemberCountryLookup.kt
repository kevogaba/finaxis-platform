package com.finaxis.platform.member

import java.util.UUID

/** The tenant's country, implemented where organisations live. */
fun interface MemberCountryLookup {
    /**
     * The ISO 3166-1 alpha-2 country of [organisationId]: the region a phone number written
     * without a country code is read in.
     */
    fun countryCode(organisationId: UUID): String
}
