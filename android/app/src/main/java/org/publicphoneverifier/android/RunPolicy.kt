package org.publicphoneverifier.android

internal object RunPolicy {
    const val MIN_INTERVAL_MINUTES = 15L
    const val MAX_RUN_MS = 5 * 60 * 1000L
    const val POLL_MS = 10 * 1000L
    const val MAX_TEMP_C = 40

    /** Runs only on charging power over Wi-Fi that Android marks unmetered. */
    fun mayRun(charging: Boolean, wifi: Boolean, unmetered: Boolean, batteryLow: Boolean) =
        charging && wifi && unmetered && !batteryLow

    /** A missing temperature reading fails closed. Charging is checked independently at each run gate. */
    fun mustStop(temperatureTenthsC: Int?) = temperatureTenthsC == null || temperatureTenthsC >= MAX_TEMP_C * 10

    fun timeLimitReached(startElapsedMs: Long, nowElapsedMs: Long) = nowElapsedMs - startElapsedMs >= MAX_RUN_MS
}

internal data class SystemInsets(val left: Int, val top: Int, val right: Int, val bottom: Int)
internal data class ViewPadding(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal object WindowInsetPolicy {
    fun apply(base: ViewPadding, bars: SystemInsets) = ViewPadding(
        base.left + bars.left, base.top + bars.top, base.right + bars.right, base.bottom + bars.bottom
    )

    fun install(view: android.view.View) {
        val base = ViewPadding(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(view) { target, windowInsets ->
            val bars = windowInsets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            val updated = apply(base, SystemInsets(bars.left, bars.top, bars.right, bars.bottom))
            target.setPadding(updated.left, updated.top, updated.right, updated.bottom)
            windowInsets
        }
        androidx.core.view.ViewCompat.requestApplyInsets(view)
    }
}
