package org.publicphoneverifier.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LegacyNodeWorkMigrationTest {
    @Test fun cancelsOnlyRetiredGlobalWorkNamesAndPreservesProfileScopedWork() {
        val canceled = mutableListOf<String>()
        LegacyNodeWorkMigration.cancelPending { canceled.add(it) }

        assertEquals(
            listOf(
                "public-node-check-v1", "bitcoin-one-time-check-v2", "bitcoin-one-time-check-v1",
                "mobile-runtime-selected-profile-v2"
            ),
            canceled
        )
        assertEquals(4, canceled.distinct().size)
        assertFalse(canceled.any { it.matches(Regex("mobile-runtime-[a-f0-9]{24}")) })
    }
}
