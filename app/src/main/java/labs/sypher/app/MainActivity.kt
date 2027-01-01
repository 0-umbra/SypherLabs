package labs.sypher.app

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import labs.sypher.app.di.AppContainer
import labs.sypher.app.domain.model.ThemeMode
import labs.sypher.app.domain.model.UserPreferences
import labs.sypher.app.ui.navigation.SypherAppShell
import labs.sypher.app.ui.theme.SypherTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val container = (application as SypherApplication).container
        dispatchOAuthCallbackIfNeeded(intent, container)

        setContent {
            val preferences by container.preferencesRepository.preferences
                .collectAsStateWithLifecycle(initialValue = UserPreferences())

            val isDark = when (preferences.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }

            DisposableEffect(isDark) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(
                        Color.TRANSPARENT,
                        Color.TRANSPARENT,
                    ) { isDark },
                    navigationBarStyle = SystemBarStyle.auto(
                        Color.TRANSPARENT,
                        Color.TRANSPARENT,
                    ) { isDark },
                )
                onDispose {}
            }

            SypherTheme(
                themeMode = preferences.themeMode,
                compactDensity = preferences.compactDensity,
            ) {
                SypherAppShell(container = container)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val container = (application as SypherApplication).container
        dispatchOAuthCallbackIfNeeded(intent, container)
    }

    private fun dispatchOAuthCallbackIfNeeded(intent: Intent?, container: AppContainer) {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return
        if (intent.getBooleanExtra(EXTRA_OAUTH_CALLBACK_HANDLED, false)) return
        val dataString = intent.dataString ?: return
        if (!container.pollinationsOAuthCoordinator.isMatchingRedirectUri(dataString)) return
        intent.putExtra(EXTRA_OAUTH_CALLBACK_HANDLED, true)
        lifecycleScope.launch {
            container.pollinationsOAuthCoordinator.handleCallbackUri(dataString)
        }
    }

    private companion object {
        const val EXTRA_OAUTH_CALLBACK_HANDLED = "labs.sypher.app.extra.OAUTH_CALLBACK_HANDLED"
    }
}
