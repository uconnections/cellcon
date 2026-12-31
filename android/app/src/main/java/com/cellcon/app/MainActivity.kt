package com.cellcon.app

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Settings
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
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.cellcon.app.ui.navigation.NavRoutes
import com.cellcon.app.ui.screens.AuthScreen
import com.cellcon.app.ui.screens.DevicesScreen
import com.cellcon.app.ui.screens.RemoteConfirmDialog
import com.cellcon.app.ui.screens.SettingsBackupScreen
import com.cellcon.app.ui.screens.ThreadDetailScreen
import com.cellcon.app.ui.screens.TimelineScreen
import com.cellcon.app.ui.theme.CellConTheme
import com.cellcon.app.ui.viewmodel.BackupFormat
import com.cellcon.app.ui.viewmodel.MainViewModel
import java.net.URLDecoder

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            CellConTheme {
                val vm: MainViewModel = viewModel()
                val navController = rememberNavController()
                val snackbarHostState = remember { SnackbarHostState() }

                val isSignedIn by vm.isSignedIn.collectAsState()
                val busy by vm.busy.collectAsState()
                val banner by vm.bannerMessage.collectAsState()
                val threads by vm.threads.collectAsState()
                val searchQuery by vm.searchQuery.collectAsState()
                val filter by vm.filter.collectAsState()
                val wsConnected by vm.wsConnected.collectAsState()
                val devices by vm.devices.collectAsState()
                val commands by vm.commands.collectAsState()
                val pendingOutbox by vm.pendingOutboxCount.collectAsState()
                val backupStatus by vm.backupStatus.collectAsState()
                val backupChunks by vm.backupChunks.collectAsState()
                val pendingConfirm by vm.pendingConfirmCommand.collectAsState()
                val requireConfirm by vm.requireRemoteConfirm.collectAsState()
                // Observe underlying streams so ThreadDetail recomposes immediately on sync
                val allSms by vm.allSms.collectAsState()
                val allCalls by vm.allCalls.collectAsState()
                val allAnnotations by vm.allAnnotations.collectAsState()

                var activeBackupFormat by remember { mutableStateOf(BackupFormat.XML) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { results ->
                    val granted = results.values.count { it }
                    vm.showMessage("Granted $granted/${results.size} permission(s)")
                    if (isSignedIn) vm.syncNow()
                }

                val requestCorePermissions = {
                    val perms = buildList {
                        add(Manifest.permission.READ_SMS)
                        add(Manifest.permission.RECEIVE_SMS)
                        add(Manifest.permission.SEND_SMS)
                        add(Manifest.permission.READ_CALL_LOG)
                        add(Manifest.permission.READ_PHONE_STATE)
                        add(Manifest.permission.READ_CONTACTS)
                        add(Manifest.permission.CALL_PHONE)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            add(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }.toTypedArray()
                    permissionLauncher.launch(perms)
                }

                val exportLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.CreateDocument("*/*")
                ) { uri ->
                    if (uri != null) vm.exportBackup(activeBackupFormat, uri)
                }

                val importLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) vm.importBackup(activeBackupFormat, uri)
                }

                LaunchedEffect(banner) {
                    val msg = banner ?: return@LaunchedEffect
                    snackbarHostState.showSnackbar(msg)
                    vm.clearBanner()
                }

                if (!isSignedIn) {
                    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
                        androidx.compose.foundation.layout.Box(modifier = Modifier.padding(padding)) {
                            AuthScreen(
                                initialServerUrl = vm.serverUrl,
                                initialDeviceName = vm.deviceName,
                                busy = busy,
                                onTestServer = vm::testServerConnection,
                                onLogin = vm::login,
                                onRegister = vm::register,
                            )
                        }
                    }
                } else {
                    val navBackStackEntry by navController.currentBackStackEntryAsState()
                    val currentRoute = navBackStackEntry?.destination?.route
                    val showBottomBar = currentRoute in setOf(
                        NavRoutes.TIMELINE,
                        NavRoutes.DEVICES,
                        NavRoutes.SETTINGS,
                    )

                    Scaffold(
                        snackbarHost = { SnackbarHost(snackbarHostState) },
                        bottomBar = {
                            if (showBottomBar) {
                                NavigationBar {
                                    NavigationBarItem(
                                        selected = currentRoute == NavRoutes.TIMELINE,
                                        onClick = {
                                            navController.navigate(NavRoutes.TIMELINE) {
                                                popUpTo(NavRoutes.TIMELINE) { inclusive = true }
                                                launchSingleTop = true
                                            }
                                        },
                                        icon = { Icon(Icons.Default.Forum, contentDescription = null) },
                                        label = { Text("Timeline") },
                                    )
                                    NavigationBarItem(
                                        selected = currentRoute == NavRoutes.DEVICES,
                                        onClick = {
                                            navController.navigate(NavRoutes.DEVICES) {
                                                launchSingleTop = true
                                            }
                                        },
                                        icon = { Icon(Icons.Default.Devices, contentDescription = null) },
                                        label = { Text("Devices") },
                                    )
                                    NavigationBarItem(
                                        selected = currentRoute == NavRoutes.SETTINGS,
                                        onClick = {
                                            navController.navigate(NavRoutes.SETTINGS) {
                                                launchSingleTop = true
                                            }
                                        },
                                        icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                                        label = { Text("Backup") },
                                    )
                                }
                            }
                        },
                    ) { padding ->
                        NavHost(
                            navController = navController,
                            startDestination = NavRoutes.TIMELINE,
                            modifier = Modifier.padding(padding),
                        ) {
                            composable(NavRoutes.TIMELINE) {
                                TimelineScreen(
                                    threads = threads,
                                    searchQuery = searchQuery,
                                    activeFilter = filter,
                                    wsConnected = wsConnected,
                                    pendingOutbox = pendingOutbox,
                                    onSearchChange = vm::setSearchQuery,
                                    onFilterChange = vm::setFilter,
                                    onSyncNow = vm::syncNow,
                                    onOpenThread = { normKey, _ ->
                                        navController.navigate(NavRoutes.thread(normKey))
                                    },
                                    onComposeNew = { recipient, message ->
                                        vm.sendSms(recipient, message, vm.currentDeviceId)
                                    },
                                )
                            }

                            composable(
                                route = NavRoutes.THREAD,
                                arguments = listOf(navArgument("normalizedKey") { type = NavType.StringType }),
                            ) { backStack ->
                                val rawKey = backStack.arguments?.getString("normalizedKey").orEmpty()
                                val normKey = URLDecoder.decode(rawKey, "UTF-8")
                                val events = remember(allSms, allCalls, normKey) {
                                    vm.eventsForThread(normKey)
                                }
                                val annotation = remember(allAnnotations, normKey) {
                                    vm.annotationForThread(normKey)
                                }
                                val displayAddress = threads.firstOrNull { it.normalizedKey == normKey }
                                    ?.displayAddress ?: normKey

                                ThreadDetailScreen(
                                    displayAddress = displayAddress,
                                    events = events,
                                    annotation = annotation,
                                    devices = devices,
                                    currentDeviceId = vm.currentDeviceId,
                                    onBack = { navController.popBackStack() },
                                    onMarkRead = { vm.markThreadRead(displayAddress) },
                                    onSendSms = { body, targetId ->
                                        vm.sendSms(displayAddress, body, targetId)
                                    },
                                    onPlaceCall = { targetId ->
                                        vm.triggerCall(displayAddress, targetId)
                                    },
                                    onSaveAnnotation = { labels, note, unread, followUp, pinned ->
                                        vm.saveAnnotation(displayAddress, labels, note, unread, followUp, pinned)
                                    },
                                )
                            }

                            composable(NavRoutes.DEVICES) {
                                DevicesScreen(
                                    devices = devices,
                                    commands = commands,
                                    onRevokeDevice = vm::revokeDevice,
                                    onRequestRemoteSync = vm::requestRemoteSync,
                                    onSendRemoteSms = { devId, num, body ->
                                        vm.sendSms(num, body, devId)
                                    },
                                    onTriggerRemoteCall = { devId, num ->
                                        vm.triggerCall(num, devId)
                                    },
                                )
                            }

                            composable(NavRoutes.SETTINGS) {
                                LaunchedEffect(Unit) {
                                    vm.refreshBackupInfo()
                                }
                                SettingsBackupScreen(
                                    serverUrl = vm.serverUrl,
                                    username = vm.username,
                                    deviceName = vm.deviceName,
                                    requireRemoteConfirm = requireConfirm,
                                    backupStatus = backupStatus,
                                    backupChunks = backupChunks,
                                    onToggleRemoteConfirm = vm::setRequireRemoteConfirmation,
                                    onRequestPermissions = requestCorePermissions,
                                    onSyncNow = vm::syncNow,
                                    onTriggerCloudBackup = vm::triggerCloudBackup,
                                    onVerifyCloudBackup = vm::verifyCloudBackup,
                                    onRestoreCloudBackup = vm::restoreCloudBackup,
                                    onRebuildBackupIndex = vm::rebuildBackupIndex,
                                    onExport = { fmt ->
                                        activeBackupFormat = fmt
                                        exportLauncher.launch("cellcon_backup_${System.currentTimeMillis()}.${fmt.extension}")
                                    },
                                    onImport = { fmt ->
                                        activeBackupFormat = fmt
                                        importLauncher.launch(arrayOf("*/*"))
                                    },
                                    onLogout = vm::logout,
                                )
                            }
                        }
                    }

                    pendingConfirm?.let { cmd ->
                        RemoteConfirmDialog(
                            command = cmd,
                            onApprove = vm::approvePendingCommand,
                            onReject = vm::rejectPendingCommand,
                        )
                    }
                }
            }
        }
    }
}
