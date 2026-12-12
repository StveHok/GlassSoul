package wtf.mahdi.glassesconnect

import android.os.Bundle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.view.WindowCompat
import java.util.Calendar
import kotlinx.coroutines.delay
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import wtf.mahdi.glassesconnect.ui.XiaoApp
import wtf.mahdi.glassesconnect.ui.theme.XiaoTheme

val LocalToggleNight = staticCompositionLocalOf<() -> Unit> { {} }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val controller = GlassesController.get(application)
        setContent {
            var manual by rememberSaveable { mutableStateOf<Boolean?>(null) }
            val evening by produceState(Calendar.getInstance().get(Calendar.HOUR_OF_DAY) !in 6..18) {
                while (true) {
                    delay(60_000)
                    value = Calendar.getInstance().get(Calendar.HOUR_OF_DAY) !in 6..18
                }
            }
            val night = manual ?: (isSystemInDarkTheme() || evening)
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !night
                    isAppearanceLightNavigationBars = !night
                }
            }
            CompositionLocalProvider(LocalToggleNight provides { manual = !night }) {
                XiaoTheme(dark = night) { XiaoApp(controller) }
            }
        }
    }
}
