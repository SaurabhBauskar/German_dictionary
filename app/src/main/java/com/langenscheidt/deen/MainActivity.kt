package com.langenscheidt.deen

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.langenscheidt.deen.model.StableKey
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { DictionaryTheme { DictionaryNavHost() } }
    }
}

@Composable
private fun DictionaryTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFFA8C8FF))
    } else {
        lightColorScheme(primary = Color(0xFF1A56A0))
    },
    content = content,
)

/**
 * The host is always composed, and screens wait for the dictionary themselves.
 * Showing it only once the dictionary is ready would lose the restored back
 * stack when Android kills the process in the background. Rule 3.
 */
@Composable
private fun DictionaryNavHost() {
    val nav = rememberNavController()
    NavHost(nav, startDestination = SEARCH) {
        // The query reaches SearchViewModel through its SavedStateHandle.
        composable(SEARCH, arguments = listOf(navArgument("query") { defaultValue = "" })) { here ->
            SearchScreen(
                onEntry = { nav.openEntry(here, it) },
                onSaved = { nav.navigate("saved") { launchSingleTop = true } },
                onDiagnostics = { nav.navigate("diagnostics") { launchSingleTop = true } },
            )
        }
        composable(
            "entry/{headword}/{homonymIndex}/{source}",
            arguments = listOf(navArgument("homonymIndex") { type = NavType.IntType }),
        ) { here ->
            EntryScreen(onEntry = { nav.openEntry(here, it) }, onBack = { nav.popFrom(here) })
        }
        composable("saved") { here ->
            SavedScreen(
                onEntry = { nav.openEntry(here, it) },
                onSearch = { nav.navigate("search?query=${Uri.encode(it)}") { launchSingleTop = true } },
                onBack = { nav.popFrom(here) },
            )
        }
        composable("diagnostics") { here -> DiagnosticsScreen(onBack = { nav.popFrom(here) }) }
    }
}

private const val SEARCH = "search?query={query}"

/**
 * One route per tap, always pushed, so Back unwinds every step. The key is the
 * ADR-001 stable key, and it is encoded because headwords contain '/' and
 * spaces. The lifecycle check drops the second tap of an accidental double tap.
 */
private fun NavController.openEntry(from: NavBackStackEntry, key: StableKey) {
    if (from.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
        navigate("entry/${Uri.encode(key.headword)}/${key.homonymIndex}/${key.source.dbValue}")
    }
}

private fun NavController.popFrom(from: NavBackStackEntry) {
    if (from.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) popBackStack()
}
