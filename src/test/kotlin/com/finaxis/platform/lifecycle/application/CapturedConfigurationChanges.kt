package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder

/**
 * A [ConfigurationChangeRecorder] that keeps what it is given, for unit tests of the provisioning
 * services. It joins no transaction, so a test using it asserts the changes made, not their
 * commit: the integration tests own the atomicity of the rows.
 */
internal class CapturedConfigurationChanges : ConfigurationChangeRecorder {
    /** Every change recorded, in call order. */
    val changes: MutableList<ConfigurationChange> = mutableListOf()

    override fun record(change: ConfigurationChange) {
        changes += change
    }
}
