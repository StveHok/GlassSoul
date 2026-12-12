package wtf.mahdi.glassesconnect.ui

import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.navigation3.runtime.NavKey

sealed interface Route : NavKey {
    /** Bottom-bar destination; switching tabs resets the back stack to that tab. */
    sealed interface Tab : Route

    data object Ai : Tab
    data object SoulMemory : Tab
    data object Device : Tab
    data object More : Tab

    data object Gallery : Route
    data class Viewer(val key: String) : Route
    /** AI photo (files/ai-images or visual memory) opened fullscreen. */
    data class AiPhoto(val path: String) : Route
    data object PcSettings : Route
    data object AiSettings : Route
    data object SpeechSettings : Route
    data object RecognitionSettings : Route
    data object SoulPersona : Route
    data object Stream : Route
    data object Settings : Route
    data class Developer(val tab: Int = 0) : Route
    /** [first]: shown at launch before onboarding skip or pairing; finishing replaces the stack with [Ai]. */
    data class Onboarding(val first: Boolean = false) : Route
}

class Navigator(private val stack: SnapshotStateList<NavKey>) {
    val top: NavKey get() = stack.last()

    fun go(route: Route) {
        if (route is Route.Tab) { stack.clear(); stack.add(route) } else stack.add(route)
    }

    fun back() {
        when {
            stack.size > 1 -> stack.removeAt(stack.lastIndex)
            top != Route.Ai -> { stack.clear(); stack.add(Route.Ai) }
        }
    }

    fun replaceAll(route: Route) { stack.clear(); stack.add(route) }
}

val LocalNav = staticCompositionLocalOf<Navigator> { error("No Navigator") }
