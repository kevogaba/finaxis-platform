package com.finaxis.platform.architecture

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `FirstPlatformAdministratorService.provision` grants the highest privilege in the system with no
 * caller and no permission check (#719), so only the start-up runner may call or reference it.
 */
class FirstPlatformAdministratorRuleTests {
    @Test
    fun `only the start-up provisioner makes a first platform administrator`() {
        val users =
            ProductionClasses.all
                .flatMap { it.methodCallsFromSelf + it.methodReferencesFromSelf }
                .filter {
                    it.targetOwner.simpleName == "FirstPlatformAdministratorService" &&
                        it.target.name == "provision"
                }.map { it.originOwner.simpleName }
                .toSet()

        assertEquals(setOf("FirstPlatformAdministratorProvisioner"), users)
    }
}
