package com.nyb0406.spicepatch

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.nyb0406.spicepatch.ui.theme.SpicePatchTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private val SpiceBg = Color(0xFF0E1419)
private val SpiceCard = Color(0xFF17212B)
private val SpiceCardBorder = Color(0xFF243444)
private val SpiceAccent = Color(0xFF7CC8F8)
private val SpiceTextPrimary = Color(0xFFF0F4F8)
private val SpiceTextSecondary = Color(0xFF9FB0C0)
private val SpiceGreen = Color(0xFF1DB954)
private val SpiceDanger = Color(0xFFF87171)
private val SpiceWarning = Color(0xFFFBBF24)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SpicePatchTheme(darkTheme = true, dynamicColor = false) {
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = SpiceBg
                ) { innerPadding ->
                    SpicePatchHome(modifier = Modifier.padding(innerPadding))
                }
            }
        }
    }
}

@Composable
fun SpicePatchHome(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedTarget by remember { mutableStateOf<TargetAppInfo?>(null) }
    var extensions by remember { mutableStateOf<List<PatchExtension>>(emptyList()) }
    var showExtensions by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf("Abhi koi target app ya APK select nahi hua") }
    var isBusy by remember { mutableStateOf(false) }
    var patchedOutput by remember { mutableStateOf<PatchOutput?>(null) }

    var showInstalledAppsDialog by remember { mutableStateOf(false) }
    var installedApps by remember { mutableStateOf<List<TargetAppInfo>>(emptyList()) }
    var isLoadingApps by remember { mutableStateOf(false) }

    var showUrlDialog by remember { mutableStateOf(false) }
    var scanReportText by remember { mutableStateOf<String?>(null) }

    var showAdGuard by remember { mutableStateOf(false) }
    var notificationAccessEnabled by remember {
        mutableStateOf(AdGuardPrefs.isNotificationListenerEnabled(context))
    }
    var autoMuteEnabled by remember {
        mutableStateOf(AdGuardPrefs.isAutoMuteEnabled(context))
    }
    var autoSkipEnabled by remember {
        mutableStateOf(AdGuardPrefs.isAutoSkipEnabled(context))
    }
    val adGuardSnapshot by AdGuardState.snapshot.collectAsState()
    val shizukuStatus by ShizukuBridge.status.collectAsState()

    LaunchedEffect(Unit) {
        ShizukuBridge.init(context)
        extensions = withContext(Dispatchers.IO) {
            ExtensionManager.loadExtensions(context)
        }
    }

    val lifecycleOwner = context as? LifecycleOwner
    DisposableEffect(lifecycleOwner) {
        if (lifecycleOwner == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    notificationAccessEnabled = AdGuardPrefs.isNotificationListenerEnabled(context)
                    ShizukuBridge.refreshStatus(context)
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }
    }

    LaunchedEffect(Unit) {
        InstallStatusBus.events.collect { message ->
            statusMessage = message
        }
    }

    val apkPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            patchedOutput = null
            statusMessage = "APK inspect ho raha hai..."
            val inspected = withContext(Dispatchers.IO) {
                ExtensionManager.inspectStorageApk(context, uri)
            }
            isBusy = false
            if (inspected != null) {
                selectedTarget = inspected
                statusMessage = "Selected APK: ${inspected.appName} (${inspected.packageName})"
            } else {
                statusMessage = "Selected file valid APK nahi hai ya inspect nahi ho paya."
            }
        }
    }

    val extensionFilePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            statusMessage = "Extension import ho raha hai..."
            val result = withContext(Dispatchers.IO) {
                ExtensionManager.importFromUri(context, uri)
            }
            extensions = withContext(Dispatchers.IO) {
                ExtensionManager.loadExtensions(context)
            }
            isBusy = false
            result.onSuccess { ext ->
                statusMessage = "Extension added: ${ext.name} (${ext.targetPackage})"
            }.onFailure { err ->
                statusMessage = "Import failed: ${err.message ?: "Unknown error"}"
            }
        }
    }

    val compatibleEnabledExtensions = remember(extensions, selectedTarget) {
        extensions.filter { it.enabled && ExtensionManager.isCompatible(it, selectedTarget) }
    }
    val extensionsButtonLabel = if (showExtensions) {
        "Extensions Band Karo"
    } else {
        "Extensions (${compatibleEnabledExtensions.size} ON)"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(SpiceBg)
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 12.dp)
        ) {
            item {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "SpicePatch",
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.Bold,
                        color = SpiceTextPrimary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Kisi bhi APK ko apne style me patch karo",
                        style = MaterialTheme.typography.bodyMedium,
                        color = SpiceTextSecondary
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            showInstalledAppsDialog = true
                            scope.launch {
                                isLoadingApps = true
                                installedApps = withContext(Dispatchers.IO) {
                                    ExtensionManager.getInstalledApps(context)
                                }
                                isLoadingApps = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !isBusy,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SpiceAccent,
                            contentColor = SpiceBg
                        )
                    ) {
                        Text(
                            text = "Select Installed App",
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Button(
                        onClick = {
                            apkPickerLauncher.launch(
                                arrayOf(
                                    "application/vnd.android.package-archive",
                                    "application/octet-stream",
                                    "*/*"
                                )
                            )
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !isBusy,
                        shape = RoundedCornerShape(50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SpiceAccent,
                            contentColor = SpiceBg
                        )
                    ) {
                        Text(
                            text = "Select APK File",
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            selectedTarget?.let { target ->
                item {
                    TargetInfoCard(target = target)
                }
                item {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                isBusy = true
                                statusMessage = "Ad strings scan shuru ho raha hai..."
                                val result = runCatching {
                                    withContext(Dispatchers.IO) {
                                        ApkPatchEngine.scanTargetAdStrings(
                                            context = context,
                                            target = target
                                        ) { progress ->
                                            scope.launch(Dispatchers.Main) {
                                                if (isBusy) {
                                                    statusMessage = progress
                                                }
                                            }
                                        }
                                    }
                                }
                                isBusy = false
                                result.onSuccess { report ->
                                    scanReportText = report
                                    statusMessage = "Ad-string scan complete for ${target.packageName}."
                                }.onFailure { err ->
                                    statusMessage =
                                        "Scan failed: ${err.message ?: err.javaClass.simpleName}"
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isBusy,
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(1.dp, SpiceCardBorder),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = SpiceAccent)
                    ) {
                        Text(
                            text = "Scan Ad Strings (Debug)",
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = SpiceCard),
                    border = BorderStroke(1.dp, SpiceCardBorder)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = SpiceAccent
                            )
                        }
                        Text(
                            text = statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = SpiceTextPrimary
                        )
                    }
                }
            }

            val currentTarget = selectedTarget
            val currentOutput = patchedOutput
            if (currentTarget != null && currentOutput != null) {
                item {
                    PatchedInstallActions(
                        target = currentTarget,
                        isBusy = isBusy,
                        onUninstall = {
                            ApkPatchEngine.promptUninstallOriginal(context, currentTarget.packageName)
                            statusMessage =
                                "Uninstall dialog khul gaya. Uninstall ke baad Install tap karein."
                        },
                        onInstall = {
                            if (!ApkPatchEngine.canInstallUnknownApps(context)) {
                                ApkPatchEngine.openUnknownAppsSettings(context)
                                statusMessage =
                                    "Settings me 'Allow from this source' enable karein, phir dubara Install tap karein."
                            } else {
                                scope.launch {
                                    statusMessage = "Installing patched APK(s)..."
                                    withContext(Dispatchers.IO) {
                                        ApkPatchEngine.installApks(
                                            context,
                                            currentOutput.signedApks
                                        )
                                    }
                                }
                            }
                        }
                    )
                }
            }

            item {
                Button(
                    onClick = { showExtensions = !showExtensions },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SpiceAccent,
                        contentColor = SpiceBg
                    )
                ) {
                    Text(
                        text = extensionsButtonLabel,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (showExtensions) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { extensionFilePickerLauncher.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f),
                            enabled = !isBusy,
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, SpiceAccent),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = SpiceAccent)
                        ) {
                            Text(
                                text = "+ File se lagao",
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        OutlinedButton(
                            onClick = { showUrlDialog = true },
                            modifier = Modifier.weight(1f),
                            enabled = !isBusy,
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, SpiceAccent),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = SpiceAccent)
                        ) {
                            Text(
                                text = "+ URL se lagao",
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                if (extensions.isEmpty()) {
                    item {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(containerColor = SpiceCard)
                        ) {
                            Text(
                                text = "Koi extension load nahi hua.",
                                modifier = Modifier.padding(16.dp),
                                color = SpiceTextSecondary,
                                style = MaterialTheme.typography.bodyMedium
                            )
                        }
                    }
                } else {
                    items(extensions, key = { it.id }) { ext ->
                        val compatible = ExtensionManager.isCompatible(ext, selectedTarget)
                        ExtensionCard(
                            ext = ext,
                            selectedTarget = selectedTarget,
                            isCompatible = compatible,
                            controlsEnabled = !isBusy,
                            onToggle = { checked ->
                                scope.launch {
                                    extensions = withContext(Dispatchers.IO) {
                                        ExtensionManager.setExtensionEnabled(context, ext.id, checked)
                                    }
                                }
                            },
                            onRemove = {
                                scope.launch {
                                    extensions = withContext(Dispatchers.IO) {
                                        ExtensionManager.deleteExtension(context, ext)
                                    }
                                    statusMessage = "Extension removed: ${ext.name}"
                                }
                            }
                        )
                    }
                }
            }

            item {
                OutlinedButton(
                    onClick = { showAdGuard = !showAdGuard },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(1.dp, if (showAdGuard) SpiceAccent else SpiceCardBorder),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = SpiceAccent)
                ) {
                    Text(
                        text = if (showAdGuard) {
                            "Live Spotify Ad Guard Band Karo"
                        } else {
                            "Live Spotify Ad Guard"
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (showAdGuard) {
                item {
                    LiveAdGuardCard(
                        notificationAccessEnabled = notificationAccessEnabled,
                        shizukuStatus = shizukuStatus,
                        autoMuteEnabled = autoMuteEnabled,
                        autoSkipEnabled = autoSkipEnabled,
                        snapshot = adGuardSnapshot,
                        onGrantNotificationAccess = {
                            AdGuardPrefs.openNotificationAccessSettings(context)
                        },
                        onShizukuAction = {
                            when (shizukuStatus) {
                                ShizukuStatus.NOT_INSTALLED ->
                                    ShizukuBridge.openShizukuDownloadPage(context)

                                ShizukuStatus.NOT_RUNNING -> {
                                    if (!ShizukuBridge.openShizukuApp(context)) {
                                        ShizukuBridge.openShizukuDownloadPage(context)
                                    }
                                }

                                ShizukuStatus.PERMISSION_NEEDED ->
                                    ShizukuBridge.requestPermission()

                                ShizukuStatus.READY ->
                                    ShizukuBridge.refreshStatus(context)
                            }
                        },
                        onAutoMuteChanged = { checked ->
                            autoMuteEnabled = checked
                            AdGuardPrefs.setAutoMuteEnabled(context, checked)
                        },
                        onAutoSkipChanged = { checked ->
                            autoSkipEnabled = checked
                            AdGuardPrefs.setAutoSkipEnabled(context, checked)
                        }
                    )
                }
            }
        }

        if (selectedTarget != null && compatibleEnabledExtensions.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = {
                    val target = selectedTarget ?: return@Button
                    scope.launch {
                        isBusy = true
                        patchedOutput = null
                        statusMessage = "Patching ${target.appName} shuru ho raha hai..."
                        val result = runCatching {
                            withContext(Dispatchers.IO) {
                                ApkPatchEngine.patchAndSignTarget(
                                    context = context,
                                    target = target,
                                    extensions = extensions
                                ) { progress ->
                                    scope.launch(Dispatchers.Main) {
                                        if (isBusy) {
                                            statusMessage = progress
                                        }
                                    }
                                }
                            }
                        }
                        isBusy = false
                        result.onSuccess { output ->
                            patchedOutput = output
                            statusMessage =
                                "Patched & signed! ${output.totalHits} DEX hits + " +
                                    "${output.nativeHits} native .so hits " +
                                    "(${output.patchedDexCount} DEX, ${output.patchedSoCount} .so) • " +
                                    "${output.signedApks.size} APK(s) ready."
                        }.onFailure { err ->
                            statusMessage =
                                "Patching failed: ${err.message ?: err.javaClass.simpleName}"
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                enabled = !isBusy,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SpiceGreen,
                    contentColor = Color(0xFF041B0D)
                )
            ) {
                Text(
                    text = if (isBusy) {
                        "Patching..."
                    } else {
                        "Patch APK (${compatibleEnabledExtensions.size} selected)"
                    },
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }

    if (showInstalledAppsDialog) {
        InstalledAppsDialog(
            apps = installedApps,
            isLoading = isLoadingApps,
            onDismiss = { showInstalledAppsDialog = false },
            onSelect = { app ->
                selectedTarget = app
                patchedOutput = null
                showInstalledAppsDialog = false
                val totalApks = 1 + app.splitApkPaths.size
                statusMessage =
                    "Selected app: ${app.appName} (${app.packageName}) • $totalApks APK(s)"
            }
        )
    }

    if (showUrlDialog) {
        ImportUrlDialog(
            onDismiss = { showUrlDialog = false },
            onImport = { url ->
                showUrlDialog = false
                scope.launch {
                    isBusy = true
                    statusMessage = "URL se extension download ho raha hai..."
                    val result = withContext(Dispatchers.IO) {
                        ExtensionManager.importFromUrl(context, url)
                    }
                    extensions = withContext(Dispatchers.IO) {
                        ExtensionManager.loadExtensions(context)
                    }
                    isBusy = false
                    result.onSuccess { ext ->
                        statusMessage = "URL extension added: ${ext.name} (${ext.targetPackage})"
                    }.onFailure { err ->
                        statusMessage = "URL import failed: ${err.message ?: "Unknown error"}"
                    }
                }
            }
        )
    }

    scanReportText?.let { report ->
        ScanReportDialog(
            report = report,
            onCopy = {
                val clipboard =
                    context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("SpicePatch Ad Scan", report))
                statusMessage = "Scan report clipboard me copy ho gaya."
            },
            onDismiss = { scanReportText = null }
        )
    }
}

@Composable
private fun TargetInfoCard(target: TargetAppInfo) {
    val splitCount = target.splitApkPaths.size
    val totalApkCount = 1 + splitCount
    val apkSummary = if (splitCount > 0) {
        "$totalApkCount APKs (base + $splitCount splits)"
    } else {
        "1 APK (standalone)"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = SpiceCard),
        border = BorderStroke(1.dp, SpiceCardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = target.appName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = SpiceTextPrimary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.width(8.dp))
                Surface(
                    shape = RoundedCornerShape(50),
                    color = SpiceAccent.copy(alpha = 0.16f)
                ) {
                    Text(
                        text = if (target.isInstalledApp) "Installed" else "Storage APK",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = SpiceAccent
                    )
                }
            }
            Text(
                text = target.packageName,
                style = MaterialTheme.typography.bodySmall,
                color = SpiceAccent
            )
            Text(
                text = "Version: ${target.versionName}  •  $apkSummary",
                style = MaterialTheme.typography.bodySmall,
                color = SpiceTextSecondary
            )
        }
    }
}

@Composable
private fun PatchedInstallActions(
    target: TargetAppInfo,
    isBusy: Boolean,
    onUninstall: () -> Unit,
    onInstall: () -> Unit
) {
    val context = LocalContext.current
    val alreadyInstalled = remember(target.packageName, target.isInstalledApp) {
        target.isInstalledApp || isPackageInstalled(context, target.packageName)
    }

    if (target.isInstalledApp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onUninstall,
                modifier = Modifier.weight(1f),
                enabled = !isBusy,
                shape = RoundedCornerShape(50),
                border = BorderStroke(1.dp, SpiceWarning),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = SpiceWarning)
            ) {
                Text(
                    text = "1. Uninstall Original",
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Button(
                onClick = onInstall,
                modifier = Modifier.weight(1f),
                enabled = !isBusy,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SpiceGreen,
                    contentColor = Color(0xFF041B0D)
                )
            ) {
                Text(
                    text = "2. Install Patched",
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onInstall,
                modifier = Modifier.fillMaxWidth(),
                enabled = !isBusy,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SpiceGreen,
                    contentColor = Color(0xFF041B0D)
                )
            ) {
                Text(
                    text = "Install Patched APK",
                    fontWeight = FontWeight.Bold
                )
            }
            if (alreadyInstalled) {
                OutlinedButton(
                    onClick = onUninstall,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isBusy,
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(1.dp, SpiceWarning),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = SpiceWarning)
                ) {
                    Text(
                        text = "Uninstall Existing (${target.packageName})",
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

private fun isPackageInstalled(context: Context, packageName: String): Boolean {
    return runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, 0)
        }
        true
    }.getOrDefault(false)
}

@Composable
private fun ExtensionCard(
    ext: PatchExtension,
    selectedTarget: TargetAppInfo?,
    isCompatible: Boolean,
    controlsEnabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onRemove: () -> Unit
) {
    val compatibilityText = when {
        selectedTarget == null -> "Target: ${ext.targetPackage}"
        isCompatible -> "Compatible with ${selectedTarget.packageName}"
        else -> "Incompatible (only for ${ext.targetPackage})"
    }
    val compatibilityColor = when {
        selectedTarget == null -> SpiceTextSecondary
        isCompatible -> SpiceGreen
        else -> SpiceWarning
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = SpiceCard),
        border = BorderStroke(1.dp, SpiceCardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = ext.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = SpiceTextPrimary
                    )
                    Text(
                        text = "Source: ${ext.source}  •  Target: ${ext.targetPackage}",
                        style = MaterialTheme.typography.labelSmall,
                        color = SpiceTextSecondary
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = ext.enabled && isCompatible,
                    onCheckedChange = onToggle,
                    enabled = isCompatible && controlsEnabled,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = SpiceBg,
                        checkedTrackColor = SpiceAccent,
                        uncheckedThumbColor = SpiceTextSecondary,
                        uncheckedTrackColor = SpiceBg
                    )
                )
            }

            if (ext.description.isNotBlank()) {
                Text(
                    text = ext.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = SpiceTextSecondary
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = compatibilityText,
                    style = MaterialTheme.typography.labelSmall,
                    color = compatibilityColor,
                    modifier = Modifier.weight(1f)
                )
                if (ext.source != ExtensionManager.SOURCE_BUILT_IN) {
                    TextButton(
                        onClick = onRemove,
                        enabled = controlsEnabled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text(
                            text = "Remove",
                            color = SpiceDanger,
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InstalledAppsDialog(
    apps: List<TargetAppInfo>,
    isLoading: Boolean,
    onDismiss: () -> Unit,
    onSelect: (TargetAppInfo) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    val filteredApps = remember(apps, searchQuery) {
        val query = searchQuery.trim().lowercase(Locale.ROOT)
        if (query.isEmpty()) {
            apps
        } else {
            apps.filter {
                it.appName.lowercase(Locale.ROOT).contains(query) ||
                    it.packageName.lowercase(Locale.ROOT).contains(query)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SpiceCard,
        titleContentColor = SpiceTextPrimary,
        textContentColor = SpiceTextPrimary,
        title = {
            Text(
                text = "Select Installed App",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 200.dp, max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = {
                        Text("Search app name or package...", color = SpiceTextSecondary)
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = SpiceTextPrimary,
                        unfocusedTextColor = SpiceTextPrimary,
                        focusedBorderColor = SpiceAccent,
                        unfocusedBorderColor = SpiceCardBorder,
                        cursorColor = SpiceAccent
                    )
                )

                when {
                    isLoading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(200.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(color = SpiceAccent)
                        }
                    }

                    filteredApps.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(140.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "Koi matching app nahi mila.",
                                color = SpiceTextSecondary
                            )
                        }
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(filteredApps, key = { it.packageName }) { app ->
                                val splitCount = app.splitApkPaths.size
                                val totalApks = 1 + splitCount
                                val isSpotify = app.packageName == ExtensionManager.SPOTIFY_PACKAGE

                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelect(app) }
                                        .padding(vertical = 8.dp, horizontal = 4.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = app.appName,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = SpiceTextPrimary,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (isSpotify) {
                                            Surface(
                                                shape = RoundedCornerShape(50),
                                                color = SpiceGreen.copy(alpha = 0.2f)
                                            ) {
                                                Text(
                                                    text = "Pinned",
                                                    modifier = Modifier.padding(
                                                        horizontal = 8.dp,
                                                        vertical = 2.dp
                                                    ),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = SpiceGreen
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = app.packageName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = SpiceAccent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "v${app.versionName} • $totalApks APK(s) ($splitCount splits)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = SpiceTextSecondary
                                    )
                                }
                                HorizontalDivider(color = SpiceCardBorder)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = SpiceAccent)
            }
        }
    )
}

@Composable
private fun ImportUrlDialog(
    onDismiss: () -> Unit,
    onImport: (String) -> Unit
) {
    var urlInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SpiceCard,
        titleContentColor = SpiceTextPrimary,
        textContentColor = SpiceTextPrimary,
        title = {
            Text(
                text = "Import Extension from URL",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Direct ya GitHub Raw URL paste karein (.json, .zip, .dex, .jar)",
                    style = MaterialTheme.typography.bodySmall,
                    color = SpiceTextSecondary
                )
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    placeholder = {
                        Text(
                            text = "https://raw.githubusercontent.com/...",
                            color = SpiceTextSecondary
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = SpiceTextPrimary,
                        unfocusedTextColor = SpiceTextPrimary,
                        focusedBorderColor = SpiceAccent,
                        unfocusedBorderColor = SpiceCardBorder,
                        cursorColor = SpiceAccent
                    )
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onImport(urlInput) },
                enabled = urlInput.isNotBlank(),
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SpiceAccent,
                    contentColor = SpiceBg
                )
            ) {
                Text("Import", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = SpiceTextSecondary)
            }
        }
    )
}

@Composable
private fun ScanReportDialog(
    report: String,
    onCopy: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SpiceCard,
        titleContentColor = SpiceTextPrimary,
        textContentColor = SpiceTextPrimary,
        title = {
            Text(
                text = "Ad-String Scan Report",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp, max = 420.dp)
                    .background(SpiceBg, RoundedCornerShape(10.dp))
                    .padding(10.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                SelectionContainer {
                    Text(
                        text = report,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = SpiceTextPrimary
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onCopy,
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SpiceAccent,
                    contentColor = SpiceBg
                )
            ) {
                Text("Copy Report", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = SpiceTextSecondary)
            }
        }
    )
}

@Composable
private fun LiveAdGuardCard(
    notificationAccessEnabled: Boolean,
    shizukuStatus: ShizukuStatus,
    autoMuteEnabled: Boolean,
    autoSkipEnabled: Boolean,
    snapshot: AdGuardSnapshot,
    onGrantNotificationAccess: () -> Unit,
    onShizukuAction: () -> Unit,
    onAutoMuteChanged: (Boolean) -> Unit,
    onAutoSkipChanged: (Boolean) -> Unit
) {
    val shizukuStatusText = when (shizukuStatus) {
        ShizukuStatus.NOT_INSTALLED -> "Not Installed"
        ShizukuStatus.NOT_RUNNING -> "Stopped"
        ShizukuStatus.PERMISSION_NEEDED -> "Permission Needed"
        ShizukuStatus.READY -> "Ready"
    }
    val shizukuStatusColor = when (shizukuStatus) {
        ShizukuStatus.READY -> SpiceGreen
        ShizukuStatus.PERMISSION_NEEDED, ShizukuStatus.NOT_RUNNING -> SpiceWarning
        ShizukuStatus.NOT_INSTALLED -> SpiceDanger
    }
    val shizukuActionLabel = when (shizukuStatus) {
        ShizukuStatus.NOT_INSTALLED -> "Install Shizuku"
        ShizukuStatus.NOT_RUNNING -> "Start Shizuku App"
        ShizukuStatus.PERMISSION_NEEDED -> "Grant Permission"
        ShizukuStatus.READY -> "Ready"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = SpiceCard),
        border = BorderStroke(1.dp, SpiceCardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Live Spotify Ad Guard",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = SpiceTextPrimary
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Notification Access",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = SpiceTextPrimary
                    )
                    Text(
                        text = if (notificationAccessEnabled) {
                            if (snapshot.serviceConnected) "Active (Connected)" else "Active"
                        } else {
                            "Required for ad detection"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (notificationAccessEnabled) SpiceGreen else SpiceWarning
                    )
                }
                if (notificationAccessEnabled) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = SpiceGreen.copy(alpha = 0.2f)
                    ) {
                        Text(
                            text = "Active",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = SpiceGreen
                        )
                    }
                } else {
                    Button(
                        onClick = onGrantNotificationAccess,
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SpiceAccent,
                            contentColor = SpiceBg
                        )
                    ) {
                        Text(
                            text = "Grant Access",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Shizuku (for 2s Auto-Skip)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = SpiceTextPrimary
                    )
                    Text(
                        text = shizukuStatusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = shizukuStatusColor
                    )
                }
                if (shizukuStatus == ShizukuStatus.READY) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = SpiceGreen.copy(alpha = 0.2f)
                    ) {
                        Text(
                            text = "Ready",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = SpiceGreen
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = onShizukuAction,
                        shape = RoundedCornerShape(50),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        border = BorderStroke(1.dp, SpiceAccent),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = SpiceAccent)
                    ) {
                        Text(
                            text = shizukuActionLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            HorizontalDivider(color = SpiceCardBorder)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-Mute Ads",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = SpiceTextPrimary
                    )
                    Text(
                        text = "Ad aate hi volume 0, song aate hi wapas",
                        style = MaterialTheme.typography.labelSmall,
                        color = SpiceTextSecondary
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = autoMuteEnabled,
                    onCheckedChange = onAutoMuteChanged,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = SpiceBg,
                        checkedTrackColor = SpiceAccent,
                        uncheckedThumbColor = SpiceTextSecondary,
                        uncheckedTrackColor = SpiceBg
                    )
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto-Skip Ads (2s via Shizuku)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = SpiceTextPrimary
                    )
                    Text(
                        text = "Shizuku se ad break turant skip karo",
                        style = MaterialTheme.typography.labelSmall,
                        color = SpiceTextSecondary
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = autoSkipEnabled,
                    onCheckedChange = onAutoSkipChanged,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = SpiceBg,
                        checkedTrackColor = SpiceGreen,
                        uncheckedThumbColor = SpiceTextSecondary,
                        uncheckedTrackColor = SpiceBg
                    )
                )
            }

            HorizontalDivider(color = SpiceCardBorder)

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Now: ${snapshot.lastTrackLabel} • Ads handled: ${snapshot.adsHandledCount}",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium,
                    color = if (snapshot.isAdActive) SpiceWarning else SpiceAccent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = snapshot.lastEvent,
                    style = MaterialTheme.typography.labelSmall,
                    color = SpiceTextSecondary
                )
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
fun SpicePatchHomePreview() {
    SpicePatchTheme(darkTheme = true, dynamicColor = false) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = SpiceBg
        ) { innerPadding ->
            SpicePatchHome(modifier = Modifier.padding(innerPadding))
        }
    }
}
