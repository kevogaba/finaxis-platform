package com.finaxis.platform.segregation

import com.finaxis.platform.architecture.ProductionClasses
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * The segregation packages are test code (#514, decision P): no production class lives in
 * `com.finaxis.platform.segregation`, so the planted leak and the probe engine can never ship.
 */
class SegregationPackageRuleTests {
    @Test
    fun `no production class lives in the segregation packages`() {
        val found =
            ProductionClasses.all
                .map { it.name }
                .filter { it.startsWith(SEGREGATION_PACKAGE) }

        assertThat(found)
            .describedAs("production classes in $SEGREGATION_PACKAGE..")
            .isEmpty()
    }

    private companion object {
        const val SEGREGATION_PACKAGE = "com.finaxis.platform.segregation"
    }
}
