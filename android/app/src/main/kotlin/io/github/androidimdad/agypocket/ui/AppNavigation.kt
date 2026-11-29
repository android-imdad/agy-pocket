package io.github.androidimdad.agypocket.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import io.github.androidimdad.agypocket.ui.macs.MacsScreen
import io.github.androidimdad.agypocket.ui.pair.PairScreen
import io.github.androidimdad.agypocket.ui.session.SessionScreen
import io.github.androidimdad.agypocket.ui.sessions.SessionsScreen
import kotlinx.serialization.Serializable

/** Where a notification tap leads: a session, or a Mac's sessions when [sessionId] is null. */
data class SessionTarget(val macId: String, val sessionId: String?)

@Serializable
data object MacsRoute

@Serializable
data object PairRoute

@Serializable
data class SessionsRoute(val macId: String)

@Serializable
data class SessionRoute(val macId: String, val sessionId: String)

@Composable
fun AppNavigation(openTarget: SessionTarget?, onTargetHandled: () -> Unit) {
    val nav = rememberNavController()

    LaunchedEffect(openTarget) {
        val target = openTarget ?: return@LaunchedEffect
        // Rebuild Macs > Sessions > Session so Back walks up from a notification.
        nav.navigate(SessionsRoute(target.macId)) {
            popUpTo<MacsRoute>()
            launchSingleTop = true
        }
        target.sessionId?.let { nav.navigate(SessionRoute(target.macId, it)) { launchSingleTop = true } }
        onTargetHandled()
    }

    NavHost(navController = nav, startDestination = MacsRoute) {
        composable<MacsRoute> {
            MacsScreen(
                onPair = { nav.navigate(PairRoute) { launchSingleTop = true } },
                onOpenMac = { macId -> nav.navigate(SessionsRoute(macId)) },
            )
        }
        composable<PairRoute> {
            PairScreen(
                onBack = { nav.popBackStack() },
                onPaired = { nav.popBackStack(MacsRoute, inclusive = false) },
            )
        }
        composable<SessionsRoute> { entry ->
            val route = entry.toRoute<SessionsRoute>()
            SessionsScreen(
                macId = route.macId,
                onBack = { nav.popBackStack() },
                onOpenSession = { sessionId -> nav.navigate(SessionRoute(route.macId, sessionId)) },
            )
        }
        composable<SessionRoute> { entry ->
            val route = entry.toRoute<SessionRoute>()
            SessionScreen(macId = route.macId, sessionId = route.sessionId, onBack = { nav.popBackStack() })
        }
    }
}
