package dev.n2k02.updater

import dev.n2k02.networkcore.VerifiedUpdateOutcome
import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkCoreApkPortTest {
    @Test fun everyCoreOutcomeRetainsItsSecurityAndRetryMeaning() {
        assertEquals(ArneApkOutcome.entries.toSet(), VerifiedUpdateOutcome.entries.map { it.toUpdaterOutcome() }.toSet())
        VerifiedUpdateOutcome.entries.forEach { assertEquals(it.name, it.toUpdaterOutcome().name) }
    }
}
