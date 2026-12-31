package labs.sypher.app.ui.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.ui.graphics.vector.ImageVector

enum class SypherDestination(
    val route: String,
    val navLabel: String,
    val title: String,
    val subtitle: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val primaryTab: Boolean,
) {
    Dashboard(
        route = "dashboard",
        navLabel = "Dashboard",
        title = "Sypher Labs",
        subtitle = "Intelligence Workspace",
        selectedIcon = Icons.Filled.Dashboard,
        unselectedIcon = Icons.Outlined.Dashboard,
        primaryTab = true,
    ),
    Discover(
        route = "discover",
        navLabel = "Discover",
        title = "Discover",
        subtitle = "Model Catalogue",
        selectedIcon = Icons.Filled.Explore,
        unselectedIcon = Icons.Outlined.Explore,
        primaryTab = true,
    ),
    Chat(
        route = "chat",
        navLabel = "Chat",
        title = "Chat",
        subtitle = "Workspace Session",
        selectedIcon = Icons.Filled.ChatBubble,
        unselectedIcon = Icons.Outlined.ChatBubbleOutline,
        primaryTab = true,
    ),
    Agents(
        route = "agents",
        navLabel = "Agents",
        title = "Agents",
        subtitle = "Blueprints & Workflows",
        selectedIcon = Icons.Filled.SmartToy,
        unselectedIcon = Icons.Outlined.SmartToy,
        primaryTab = true,
    ),
    Connections(
        route = "connections",
        navLabel = "Connections",
        title = "Connections",
        subtitle = "Provider Gateways",
        selectedIcon = Icons.Filled.Hub,
        unselectedIcon = Icons.Outlined.Hub,
        primaryTab = true,
    ),
    Settings(
        route = "settings",
        navLabel = "Settings",
        title = "Settings",
        subtitle = "Preferences & Info",
        selectedIcon = Icons.Filled.Settings,
        unselectedIcon = Icons.Outlined.Settings,
        primaryTab = false,
    ),
    ;

    companion object {
        val primaryTabs: List<SypherDestination> = entries.filter { it.primaryTab }

        fun fromRoute(route: String?): SypherDestination =
            entries.firstOrNull { it.route == route } ?: Dashboard
    }
}
