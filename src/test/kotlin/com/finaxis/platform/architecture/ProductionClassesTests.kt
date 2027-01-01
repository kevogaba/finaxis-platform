package com.finaxis.platform.architecture

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.tngtech.archunit.core.domain.JavaClass
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The two light views of the production classes say what the whole model says. */
class ProductionClassesTests {
    @Test
    fun `the names are those of the whole model`() {
        val modelled = ProductionClasses.all.map { it.name }.toSet()

        assertThat(modelled).isNotEmpty()
        assertThat(ProductionClasses.names).isEqualTo(modelled)
    }

    @Test
    fun `the classes that mention a type hold every class that depends on it`() {
        val cipher = TenantDataCipher::class.java

        val users =
            ProductionClasses.all
                .filter { it.uses(cipher) }
                .map { it.name }
                .toSet()
        val light = ProductionClasses.mentioning(cipher).filter { it.uses(cipher) }

        assertThat(users).isNotEmpty()
        assertThat(light.map { it.name }.toSet()).isEqualTo(users)
    }

    private fun JavaClass.uses(type: Class<*>): Boolean =
        directDependenciesFromSelf.any { it.targetClass.name == type.name }
}
