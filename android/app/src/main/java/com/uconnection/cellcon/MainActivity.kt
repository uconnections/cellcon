package com.uconnection.cellcon

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.uconnection.cellcon.ui.navigation.NavRoutes
import com.uconnection.cellcon.ui.screens.AuthScreen
import com.uconnection.cellcon.ui.screens.BackupHomeScreen
import com.uconnection.cellcon.ui.screens.CallLogsScreen
import com.uconnection.cellcon.ui.screens.ContactsScreen
import com.uconnection.cellcon.ui.screens.DevicesScreen
import com.uconnection.cellcon.ui.screens.PermissionsScreen
import com.uconnection.cellcon.ui.screens.SmsLogsScreen
import com.uconnection.cellcon.ui.theme.CellConTheme
import com.uconnection.cellcon.ui.viewmodel.ExportTarget
import com.uconnection.cellcon.ui.viewmodel.MainViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            CellConTheme {
                val vm: MainViewModel = viewModel()
                val snackbarHostState = remember { SnackbarHostState() }

                val permissionsGranted by vm.permissionsGranted.collectAsState()
                val isSignedIn by vm.isSignedIn.collectAsState()
                val busy by vm.busy.collectAsState()
                val banner by vm.bannerMessage.collectAsState()
                val wsConnected by vm.wsConnected.collectAsState()
                val calls by vm.calls.collectAsState()
                val sms by vm.sms.collectAsState()
                val contacts by vm.contacts.collectAsState()
                val devices by vm.devices.collectAsState()
                val pendingOutbox by vm.pendingOutboxCount.collectAsState()
                val vaultStats by vm.vaultStats.collectAsState()
                val lastBackupAtMs by vm.lastBackupAtMs.collectAsState()

                var skippedPermissions by remember { mutableStateOf(false) }
                var activeTarget by remember { mutableStateOf(ExportTarget.ALL_JSON) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    vm.refreshPermissionsState()
                }

                val exportLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("*/*")
                ) { uri ->
                    if (uri != null) vm.exportToUri(activeTarget, uri)
                }

                val importLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) vm.importFromUri(activeTarget, uri)
                }

                LaunchedEffect(banner) {
                    val msg = banner ?: return@LaunchedEffect
                    snackbarHostState.showSnackbar(msg)
                    vm.clearBanner()
                }

                when {
                    // Step 1 on first launch: ask for read-only permissions FIRST
                    !isSignedIn && !permissionsGranted && !skippedPermissions -> {
                        Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
                            Box(modifier = Modifier.padding(padding)) {
                                PermissionsScreen(
                                    onGrantPermissions = {
                                        permissionLauncher.launch(
                                            arrayOf(
                                                Manifest.permission.READ_CALL_LOG,
                                                Manifest.permission.READ_SMS,
                                                Manifest.permission.READ_CONTACTS,
                                            )
                                        )
                                    },
                                    onContinueAnyway = { skippedPermissions = true },
                                )
                            }
                        }
                    }

                    // Step 2: set username + passphrase (hardcoded Cloudflare backend — no URL!)
                    !isSignedIn -> {
                        Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
                            Box(modifier = Modifier.padding(padding)) {
                                AuthScreen(
                                    initialDeviceName = vm.deviceName,
                                    busy = busy,
                                    onRegister = vm::register,
                                    onLogin = vm::login,
                                )
                            }
                        }
                    }

                    // Step 3: done — live read-only backup vault!
                    else -> {
                        val navController = rememberNavController()
                        val navBackStackEntry by navController.currentBackStackEntryAsState()
                        val currentRoute = navBackStackEntry?.destination?.route
                        val showBottomBar = currentRoute in setOf(
                            NavRoutes.HOME,
                            NavRoutes.CALLS,
                            NavRoutes.SMS,
                            NavRoutes.CONTACTS,
                        )

                        Scaffold(
                            snackbarHost = { SnackbarHost(snackbarHostState) },
                            bottomBar = {
                                if (showBottomBar) {
                                    NavigationBar {
                                        NavigationBarItem(
                                            selected = currentRoute == NavRoutes.HOME,
                                            onClick = {
                                                navController.navigate(NavRoutes.HOME) {
                                                    popUpTo(NavRoutes.HOME) { inclusive = true }
                                                    launchSingleTop = true
                                                }
                                            },
                                            icon = { Icon(Icons.Default.CloudDone, contentDescription = null) },
                                            label = { Text("Backup") },
                                        )
                                        NavigationBarItem(
                                            selected = currentRoute == NavRoutes.CALLS,
                                            onClick = { navController.navigate(NavRoutes.CALLS) { launchSingleTop = true } },
                                            icon = { Icon(Icons.Default.Call, contentDescription = null) },
                                            label = { Text("Calls") },
                                        )
                                        NavigationBarItem(
                                            selected = currentRoute == NavRoutes.SMS,
                                            onClick = { navController.navigate(NavRoutes.SMS) { launchSingleTop = true } },
                                            icon = { Icon(Icons.Default.Sms, contentDescription = null) },
                                            label = { Text("SMS") },
                                        )
                                        NavigationBarItem(
                                            selected = currentRoute == NavRoutes.CONTACTS,
                                            onClick = { navController.navigate(NavRoutes.CONTACTS) { launchSingleTop = true } },
                                            icon = { Icon(Icons.Default.Contacts, contentDescription = null) },
                                            label = { Text("Contacts") },
                                        )
                                    }
                                }
                            },
                        ) { padding ->
                            NavHost(
                                navController = navController,
                                startDestination = NavRoutes.HOME,
                                modifier = Modifier.padding(padding),
                            ) {
                                composable(NavRoutes.HOME) {
                                    BackupHomeScreen(
                                        username = vm.username,
                                        deviceName = vm.deviceName,
                                        wsConnected = wsConnected,
                                        callsCount = calls.size,
                                        smsCount = sms.size,
                                        contactsCount = contacts.size,
                                        pendingOutbox = pendingOutbox,
                                        lastBackupAtMs = lastBackupAtMs,
                                        vaultStats = vaultStats,
                                        busy = busy,
                                        onBackupNow = vm::backupNow,
                                        onOpenDevices = { navController.navigate(NavRoutes.DEVICES) },
                                        onExport = { target ->
                                            activeTarget = target
                                            exportLauncher.launch(target.defaultFileName)
                                        },
                                        onImport = { target ->
                                            activeTarget = target
                                            importLauncher.launch(arrayOf("*/*"))
                                        },
                                    )
                                }
                                composable(NavRoutes.CALLS) { CallLogsScreen(calls) }
                                composable(NavRoutes.SMS) { SmsLogsScreen(sms) }
                                composable(NavRoutes.CONTACTS) { ContactsScreen(contacts) }
                                composable(NavRoutes.DEVICES) {
                                    DevicesScreen(
                                        devices = devices,
                                        onBack = { navController.popBackStack() },
                                        onRevokeDevice = vm::revokeDevice,
                                        onLogout = vm::logout,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
