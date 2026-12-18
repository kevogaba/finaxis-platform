package com.finaxis.platform.architecture.fixtures.marketcode

/**
 * Planted violations of `MarketCodeLiteralRuleTests`: a country check on an ISO 3166 alpha-2 code,
 * a comparison on a pack code and a prefix test on a pack code, all outside `regulatory` (ADR 0060
 * D6 and W3 step 6). The rule must find exactly these three literals. This file is test source, so
 * it compiles, but production scans never see it.
 */
internal object PlantedMarketChecks {
    /** A country comparison: forbidden outside `regulatory`. */
    fun isTanzanian(countryCode: String): Boolean = countryCode == "TZ"

    /** A pack comparison: forbidden outside `regulatory`. */
    fun isKenyanDepositTaker(packCode: String): Boolean = packCode == "KE-SASRA-DT"

    /** A prefix test on a pack code, the form that names every pack of a market: forbidden. */
    fun isAnyKenyanPack(packCode: String): Boolean = packCode.startsWith("KE-")
}
