package moe.shizuku.manager.home

/**
 * Experimental Power-User Tools Hub.
 *
 * Uses the exact same header, staggered card layout, pull-down search bar, Revival Options skull,
 * and bottom overscroll lock trigger as HomeActivity, starting with System Score followed by
 * all experimental & advanced power-user modules cleanly categorized.
 */
class PowerUserHubActivity : HomeActivity() {
    override val homeMode: HomeAdapter.Mode get() = HomeAdapter.Mode.POWER_USER_HUB
    override val showBootSplash: Boolean get() = false
    override val showBackArrow: Boolean get() = true
    override val pageTitle: CharSequence get() = "Experimental Tools"
    override val enableOverscrollUnlockKey: Boolean get() = true
}
