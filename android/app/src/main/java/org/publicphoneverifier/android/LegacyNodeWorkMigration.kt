package org.publicphoneverifier.android

/** Cancels old global work names; profile-ID work is intentionally not affected. */
internal object LegacyNodeWorkMigration {
    private val retiredUniqueNames = listOf(
        "public-node-check-v1",
        "bitcoin-one-time-check-v2",
        "bitcoin-one-time-check-v1",
        "mobile-runtime-selected-profile-v2"
    )

    internal fun cancelPending(cancelUniqueWork: (String) -> Unit) {
        retiredUniqueNames.forEach(cancelUniqueWork)
    }
}
