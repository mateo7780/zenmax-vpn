package com.zenmax.vpn.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.List
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.zenmax.vpn.ZenMaxApplication

sealed class Screen(val route: String, val label: String, val icon: ImageVector, val selectedIcon: ImageVector) {
    data object Home : Screen("home", "Home", Icons.Outlined.Home, Icons.Filled.Home)
    data object Profiles : Screen("profiles", "Profiles", Icons.Outlined.List, Icons.Filled.List)
    data object Servers : Screen("servers", "Servers", Icons.Outlined.List, Icons.Filled.List)
    data object Logs : Screen("logs", "Logs", Icons.Outlined.Home, Icons.Filled.Home)
    data object Settings : Screen("settings", "Settings", Icons.Outlined.Settings, Icons.Filled.Settings)
}

val bottomNavItems = listOf(Screen.Home, Screen.Profiles, Screen.Servers, Screen.Logs, Screen.Settings)

@Composable
fun NavigationRoot(app: ZenMaxApplication) {
    val navController = rememberNavController()
    Scaffold(bottomBar = { ZenBottomBar(navController) }) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding)) {
            AppNavHost(navController)
        }
    }
}

fun navigateToTab(navController: NavHostController, route: String) {
    navController.navigate(route) {
        popUpTo(navController.graph.findStartDestination().id) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
fun AppNavHost(navController: NavHostController, startDestination: String = Screen.Home.route) {
    NavHost(navController = navController, startDestination = startDestination) {
        composable(Screen.Home.route) {
            HomeScreen(
                onNavigateToServers = { navigateToTab(navController, Screen.Servers.route) },
                onNavigateToProfiles = { navigateToTab(navController, Screen.Profiles.route) }
            )
        }
        composable(Screen.Profiles.route) { ProfilesScreen(onNavigateToServers = { navigateToTab(navController, Screen.Servers.route) }) }
        composable(Screen.Servers.route) { ServersScreen() }
        composable(Screen.Logs.route) { LogsScreen() }
        composable(Screen.Settings.route) { SettingsScreen() }
    }
}

@Composable
fun ZenBottomBar(navController: NavHostController) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination
    NavigationBar {
        bottomNavItems.forEach { screen ->
            val selected = currentDestination?.hierarchy?.any { it.route == screen.route } == true
            NavigationBarItem(
                selected = selected,
                onClick = {
                    navigateToTab(navController, screen.route)
                },
                icon = { Icon(imageVector = if (selected) screen.selectedIcon else screen.icon, contentDescription = screen.label) },
                label = { Text(screen.label) }
            )
        }
    }
}
