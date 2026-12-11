package com.autoflowbot.ui

import android.app.Activity
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.autoflowbot.config.DefaultConfig
import com.autoflowbot.model.BotLogEntry
import com.autoflowbot.model.BotRuntimeState
import com.autoflowbot.model.BotStatus
import com.autoflowbot.model.LogLevel
import com.autoflowbot.model.PermissionStatus
import com.autoflowbot.model.SavedAccount
import com.autoflowbot.service.MediaProjectionCapture
import com.autoflowbot.service.ScreenCaptureService
import com.autoflowbot.ui.theme.AutoFlowBotTheme
import com.autoflowbot.util.PermissionUtils

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AutoFlowBotTheme {
                AutoFlowBotScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AutoFlowBotScreen(
    viewModel: MainViewModel = viewModel()
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val clipboardManager = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val runtimeState by viewModel.runtimeState.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val ocrCaptureReady by MediaProjectionCapture.ready.collectAsStateWithLifecycle()

    var pendingStartAfterOcrGrant by remember { mutableStateOf(false) }

    val screenCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            ScreenCaptureService.start(context, result.resultCode, data)
            if (pendingStartAfterOcrGrant) {
                pendingStartAfterOcrGrant = false
                viewModel.startBot()
            }
        } else {
            pendingStartAfterOcrGrant = false
            Toast.makeText(context, "Chưa cấp quyền Quét màn hình OCR", Toast.LENGTH_SHORT).show()
        }
    }

    fun requestScreenCapturePermission(startAfterGrant: Boolean = false) {
        val pm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (pm == null) {
            Toast.makeText(context, "Thiết bị không hỗ trợ MediaProjection", Toast.LENGTH_SHORT).show()
            return
        }
        pendingStartAfterOcrGrant = startAfterGrant
        screenCaptureLauncher.launch(pm.createScreenCaptureIntent())
    }

    // Cập nhật lại trạng thái quyền mỗi khi quay lại từ Cài đặt hệ thống
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { message ->
            snackbarHostState.showSnackbar(message)
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    val appVersionLabel = remember(context) {
        val versionName = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "1.0" }
        "v$versionName (cfg v${DefaultConfig.DEFAULT_CONFIG_VERSION})"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "AutoFlowBot",
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = appVersionLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text(
                            text = "Trạng thái: ${runtimeState.status.label}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Thanh điều khiển & Nhật ký (Live Log)
            ControlAndLogCard(
                runtimeState = runtimeState,
                logs = logs,
                startStage = uiState.startStage,
                onStartStageChange = viewModel::onStartStageChange,
                onSaveConfig = { viewModel.saveConfig(showToast = true) },
                onStartBot = {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !ocrCaptureReady) {
                        requestScreenCapturePermission(startAfterGrant = true)
                    } else {
                        viewModel.startBot()
                    }
                },
                onEmergencyStop = viewModel::emergencyStop,
                onClearLogs = viewModel::clearLogs
            )

            // 2. Bảng kiểm tra quyền
            PermissionChecklistCard(
                permissions = uiState.permissions,
                serviceConnected = runtimeState.serviceConnected,
                ocrCaptureReady = ocrCaptureReady,
                onOpenAccessibility = { PermissionUtils.openAccessibilitySettings(context) },
                onOpenInstallPackages = { PermissionUtils.openUnknownSourcesSettings(context) },
                onOpenBatteryOptimization = { PermissionUtils.openBatteryOptimizationSettings(context) },
                onRequestScreenCapture = { requestScreenCapturePermission(startAfterGrant = false) },
                onOpenAppDetails = { PermissionUtils.openAppDetailsSettings(context) }
            )

            // 3. Khu vực Link & Đồng bộ Server
            LinkAndSyncCard(
                downloadUrl = uiState.downloadUrl,
                remoteConfigUrl = uiState.remoteConfigUrl,
                autoSyncOnRun = uiState.autoSyncOnRun,
                isFetching = uiState.isFetchingServerConfig,
                onDownloadUrlChange = viewModel::onDownloadUrlChange,
                onPasteDownloadUrl = {
                    val clip = clipboardManager.getText()?.text?.trim().orEmpty()
                    if (clip.isNotEmpty()) {
                        viewModel.onDownloadUrlChange(clip)
                    } else {
                        Toast.makeText(context, "Clipboard đang trống", Toast.LENGTH_SHORT).show()
                    }
                },
                onClearDownloadUrl = { viewModel.onDownloadUrlChange("") },
                onRemoteConfigUrlChange = viewModel::onRemoteConfigUrlChange,
                onFetchServerConfig = viewModel::fetchConfigFromServer,
                onAutoSyncOnRunChange = viewModel::onAutoSyncOnRunChange
            )

            // 4. Khu vực Nhập tài khoản & mật khẩu (có lưu cục bộ & đồng bộ máy chủ)
            AccountCredentialsCard(
                username = uiState.accountUsername,
                password = uiState.accountPassword,
                autoFillLogin = uiState.autoFillLogin,
                savedAccounts = uiState.savedAccounts,
                serverUrl = uiState.accountServerUrl,
                serverApiKey = uiState.accountServerApiKey,
                isSyncingAccounts = uiState.isSyncingAccounts,
                onUsernameChange = viewModel::onAccountUsernameChange,
                onPasswordChange = viewModel::onAccountPasswordChange,
                onAutoFillLoginChange = viewModel::onAutoFillLoginChange,
                onSaveAccountLocally = viewModel::saveAccountLocally,
                onClearAccountFields = viewModel::clearAccountFields,
                onSelectSavedAccount = viewModel::selectSavedAccount,
                onDeleteSavedAccount = viewModel::deleteSavedAccount,
                onServerUrlChange = viewModel::onAccountServerUrlChange,
                onServerApiKeyChange = viewModel::onAccountServerApiKeyChange,
                onPushAccountsToServer = viewModel::pushAccountsToServer,
                onPullAccountsFromServer = viewModel::pullAccountsFromServer
            )

            // 5. Khu vực Tùy chỉnh nhanh
            QuickSettingsCard(
                targetPackage = uiState.targetPackage,
                stepDelaySecondsText = uiState.stepDelaySecondsText,
                installTimeoutSecondsText = uiState.installTimeoutSecondsText,
                autoConfirmInstall = uiState.autoConfirmInstall,
                autoLaunchAndRun = uiState.autoLaunchAndRun,
                showFloatingLog = uiState.showFloatingLog,
                stepsJson = uiState.stepsJson,
                stepsJsonError = uiState.stepsJsonError,
                onTargetPackageChange = viewModel::onTargetPackageChange,
                onStepDelayChange = viewModel::onStepDelaySecondsChange,
                onInstallTimeoutChange = viewModel::onInstallTimeoutSecondsChange,
                onAutoConfirmChange = viewModel::onAutoConfirmInstallChange,
                onAutoLaunchChange = viewModel::onAutoLaunchAndRunChange,
                onShowFloatingLogChange = viewModel::onShowFloatingLogChange,
                onStepsJsonChange = viewModel::onStepsJsonChange,
                onFormatStepsJson = viewModel::formatStepsJson
            )

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun PermissionChecklistCard(
    permissions: PermissionStatus,
    serviceConnected: Boolean,
    ocrCaptureReady: Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenInstallPackages: () -> Unit,
    onOpenBatteryOptimization: () -> Unit,
    onRequestScreenCapture: () -> Unit,
    onOpenAppDetails: () -> Unit
) {
    SectionCard(title = "2. Kiểm tra quyền hệ thống") {
        PermissionRow(
            title = "Quyền Trợ năng (Accessibility Service)",
            subtitle = when {
                permissions.accessibilityEnabled && serviceConnected ->
                    "Đã bật & đang kết nối"
                permissions.accessibilityEnabled && !serviceConnected ->
                    "Hệ thống chưa gắn lại service sau khi cập nhật APK — hãy tắt rồi bật lại"
                else ->
                    "Bắt buộc để tự bấm cài đặt và thao tác UI"
            },
            granted = permissions.accessibilityEnabled && serviceConnected,
            onClick = onOpenAccessibility
        )
        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
        PermissionRow(
            title = "Cài đặt ứng dụng không xác định",
            subtitle = "REQUEST_INSTALL_PACKAGES (để cài file .apk)",
            granted = permissions.canInstallPackages,
            onClick = onOpenInstallPackages
        )
        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
        PermissionRow(
            title = "Bỏ qua tối ưu hóa pin",
            subtitle = "Giúp bot chạy ổn định không bị hệ thống đóng ngầm",
            granted = permissions.ignoringBatteryOptimizations,
            onClick = onOpenBatteryOptimization
        )
        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
        PermissionRow(
            title = "Quét chữ toàn màn hình (OCR)",
            subtitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (ocrCaptureReady) "Đang dùng MediaProjection OCR" else "Tự động qua Trợ năng (hoặc bấm Bật để dùng MediaProjection)"
            } else {
                "Bắt buộc trên Android 8–10 để đọc nút 'Đăng nhập nhanh' & mã 6 ký tự trên Roblox"
            },
            granted = ocrCaptureReady || Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
            onClick = onRequestScreenCapture
        )

        Spacer(modifier = Modifier.height(10.dp))

        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = Icons.Default.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier
                        .size(20.dp)
                        .padding(top = 2.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Lưu ý Android 13+ (cài APK ngoài): Nếu nút bật Trợ năng bị mờ, hãy vào Thông tin ứng dụng → bấm dấu 3 chấm (góc trên phải) → chọn \"Cho phép cài đặt bị hạn chế\" (Allow restricted settings).",
                        style = MaterialTheme.typography.bodySmall
                    )
                    TextButton(
                        onClick = onOpenAppDetails,
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "Mở Thông tin ứng dụng",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
            contentDescription = null,
            tint = if (granted) Color(0xFF2E7D32) else Color(0xFFEF6C00),
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = if (granted) "Trạng thái: Đã bật" else "Trạng thái: Chưa bật",
                style = MaterialTheme.typography.labelSmall,
                color = if (granted) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.Medium
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        FilledTonalButton(
            onClick = onClick,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(text = if (granted) "Xem" else "Bật", fontSize = 12.sp)
        }
    }
}

@Composable
private fun LinkAndSyncCard(
    downloadUrl: String,
    remoteConfigUrl: String,
    autoSyncOnRun: Boolean,
    isFetching: Boolean,
    onDownloadUrlChange: (String) -> Unit,
    onPasteDownloadUrl: () -> Unit,
    onClearDownloadUrl: () -> Unit,
    onRemoteConfigUrlChange: (String) -> Unit,
    onFetchServerConfig: () -> Unit,
    onAutoSyncOnRunChange: (Boolean) -> Unit
) {
    SectionCard(title = "3. Link tải ứng dụng & Đồng bộ Server") {
        OutlinedTextField(
            value = downloadUrl,
            onValueChange = onDownloadUrlChange,
            label = { Text("Link tải ứng dụng trực tiếp (.apk hoặc CH Play)") },
            placeholder = { Text("https://server.com/app.apk hoặc link CH Play") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onPasteDownloadUrl,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Dán nhanh")
            }
            OutlinedButton(
                onClick = onClearDownloadUrl,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Clear, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Xóa")
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        OutlinedTextField(
            value = remoteConfigUrl,
            onValueChange = onRemoteConfigUrlChange,
            label = { Text("Link Remote Config JSON") },
            placeholder = { Text("https://server.com/bot-config.json") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(8.dp))
        Button(
            onClick = onFetchServerConfig,
            enabled = !isFetching,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (isFetching) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Đang tải cấu hình...")
            } else {
                Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Tải cấu hình từ Server")
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        SwitchRow(
            label = "Tự động cập nhật cấu hình từ server mỗi khi bấm Chạy",
            checked = autoSyncOnRun,
            onCheckedChange = onAutoSyncOnRunChange
        )
    }
}

@Composable
private fun AccountCredentialsCard(
    username: String,
    password: String,
    autoFillLogin: Boolean,
    savedAccounts: List<SavedAccount>,
    serverUrl: String,
    serverApiKey: String,
    isSyncingAccounts: Boolean,
    onUsernameChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onAutoFillLoginChange: (Boolean) -> Unit,
    onSaveAccountLocally: () -> Unit,
    onClearAccountFields: () -> Unit,
    onSelectSavedAccount: (SavedAccount) -> Unit,
    onDeleteSavedAccount: (String) -> Unit,
    onServerUrlChange: (String) -> Unit,
    onServerApiKeyChange: (String) -> Unit,
    onPushAccountsToServer: () -> Unit,
    onPullAccountsFromServer: () -> Unit
) {
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
    var apiKeyVisible by rememberSaveable { mutableStateOf(false) }
    var serverSyncExpanded by rememberSaveable { mutableStateOf(false) }

    SectionCard(title = "4. Tài khoản & mật khẩu (Cục bộ & Máy chủ)") {
        OutlinedTextField(
            value = username,
            onValueChange = onUsernameChange,
            label = { Text("Tài khoản (Username / Email)") },
            placeholder = { Text("Nhập tài khoản cần đăng nhập") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            label = { Text("Mật khẩu (Password)") },
            placeholder = { Text("Nhập mật khẩu") },
            singleLine = true,
            visualTransformation = if (passwordVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                    Icon(
                        imageVector = if (passwordVisible) {
                            Icons.Default.VisibilityOff
                        } else {
                            Icons.Default.Visibility
                        },
                        contentDescription = if (passwordVisible) "Ẩn mật khẩu" else "Hiện mật khẩu"
                    )
                }
            },
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onSaveAccountLocally,
                modifier = Modifier.weight(1.4f)
            ) {
                Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Lưu TK & MK")
            }
            OutlinedButton(
                onClick = onClearAccountFields,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Clear, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Xóa trắng")
            }
        }

        if (savedAccounts.isNotEmpty()) {
            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider()
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Tài khoản đã lưu cục bộ (${savedAccounts.size}) — bấm để chọn nhanh:",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                savedAccounts.forEach { acc ->
                    val isSelected = acc.username.equals(username.trim(), ignoreCase = true)
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectSavedAccount(acc) }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = acc.username,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                )
                                Text(
                                    text = "Mật khẩu: ${"•".repeat(acc.password.length.coerceIn(4, 10))}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(
                                onClick = { onSelectSavedAccount(acc) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(if (isSelected) "Đang dùng" else "Chọn")
                            }
                            IconButton(
                                onClick = { onDeleteSavedAccount(acc.username) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = "Xóa tài khoản đã lưu",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { serverSyncExpanded = !serverSyncExpanded }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Đồng bộ tài khoản lên Máy chủ (Server API)",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = if (serverSyncExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null
            )
        }

        AnimatedVisibility(visible = serverSyncExpanded) {
            Column {
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = onServerUrlChange,
                    label = { Text("Link API máy chủ (GET / POST JSON)") },
                    placeholder = { Text("https://server-cua-ban.com/api/accounts") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedTextField(
                    value = serverApiKey,
                    onValueChange = onServerApiKeyChange,
                    label = { Text("API Key / Token bảo mật (tùy chọn)") },
                    placeholder = { Text("Gửi qua header Authorization Bearer & X-API-Key") },
                    singleLine = true,
                    visualTransformation = if (apiKeyVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                            Icon(
                                imageVector = if (apiKeyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (apiKeyVisible) "Ẩn API Key" else "Hiện API Key"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onPushAccountsToServer,
                        enabled = !isSyncingAccounts,
                        modifier = Modifier.weight(1f)
                    ) {
                        if (isSyncingAccounts) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Lưu lên Server")
                    }
                    OutlinedButton(
                        onClick = onPullAccountsFromServer,
                        enabled = !isSyncingAccounts,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Tải từ Server")
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Định dạng JSON: {\"accounts\":[{\"username\":\"...\",\"password\":\"...\"}]} (POST để lưu lên, GET để tải về).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        SwitchRow(
            label = "Tự động điền tài khoản & mật khẩu sau khi mở app",
            checked = autoFillLogin,
            onCheckedChange = onAutoFillLoginChange
        )

        Text(
            text = "Mẹo: Có thể dùng {{username}} và {{password}} trong bước input_text của JSON nếu muốn tự chỉ định ID ô nhập.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun QuickSettingsCard(
    targetPackage: String,
    stepDelaySecondsText: String,
    installTimeoutSecondsText: String,
    autoConfirmInstall: Boolean,
    autoLaunchAndRun: Boolean,
    showFloatingLog: Boolean,
    stepsJson: String,
    stepsJsonError: String?,
    onTargetPackageChange: (String) -> Unit,
    onStepDelayChange: (String) -> Unit,
    onInstallTimeoutChange: (String) -> Unit,
    onAutoConfirmChange: (Boolean) -> Unit,
    onAutoLaunchChange: (Boolean) -> Unit,
    onShowFloatingLogChange: (Boolean) -> Unit,
    onStepsJsonChange: (String) -> Unit,
    onFormatStepsJson: () -> Unit
) {
    var jsonExpanded by rememberSaveable { mutableStateOf(false) }

    SectionCard(title = "5. Tùy chỉnh nhanh & Kịch bản") {
        OutlinedTextField(
            value = targetPackage,
            onValueChange = onTargetPackageChange,
            label = { Text("Tên gói ứng dụng đích (Package Name)") },
            placeholder = { Text("com.example.targetapp") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = stepDelaySecondsText,
                onValueChange = onStepDelayChange,
                label = { Text("Chờ giữa bước (giây)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = installTimeoutSecondsText,
                onValueChange = onInstallTimeoutChange,
                label = { Text("Chờ cài tối đa (giây)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        SwitchRow(
            label = "Tự động bấm xác nhận cài đặt hệ thống",
            checked = autoConfirmInstall,
            onCheckedChange = onAutoConfirmChange
        )

        SwitchRow(
            label = "Cài xong tự mở app và chạy chuỗi thao tác tiếp theo",
            checked = autoLaunchAndRun,
            onCheckedChange = onAutoLaunchChange
        )

        SwitchRow(
            label = "Hiện cửa sổ nổi (PiP) xem log trực tiếp khi chạy",
            checked = showFloatingLog,
            onCheckedChange = onShowFloatingLogChange
        )

        Spacer(modifier = Modifier.height(6.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable { jsonExpanded = !jsonExpanded }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "JSON chuỗi bước thao tác (steps)",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (stepsJsonError == null) {
                        "Cú pháp JSON hợp lệ • Chạm để ${if (jsonExpanded) "thu gọn" else "mở rộng"}"
                    } else {
                        "Có lỗi cú pháp JSON • Chạm để kiểm tra"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (stepsJsonError == null) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
            }
            Icon(
                imageVector = if (jsonExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null
            )
        }

        AnimatedVisibility(visible = jsonExpanded) {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = stepsJson,
                    onValueChange = onStepsJsonChange,
                    isError = stepsJsonError != null,
                    textStyle = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    ),
                    minLines = 6,
                    maxLines = 14,
                    modifier = Modifier.fillMaxWidth()
                )
                if (stepsJsonError != null) {
                    Text(
                        text = stepsJsonError,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onFormatStepsJson) {
                        Text("Kiểm tra & Định dạng JSON")
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlAndLogCard(
    runtimeState: BotRuntimeState,
    logs: List<BotLogEntry>,
    startStage: Int,
    onStartStageChange: (Int) -> Unit,
    onSaveConfig: () -> Unit,
    onStartBot: () -> Unit,
    onEmergencyStop: () -> Unit,
    onClearLogs: () -> Unit
) {
    val listState = rememberLazyListState()

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.lastIndex)
        }
    }

    SectionCard(title = "1. Điều khiển & Nhật ký hoạt động") {
        // Thanh trạng thái chạy hiện tại
        Surface(
            color = when (runtimeState.status) {
                BotStatus.ERROR -> MaterialTheme.colorScheme.errorContainer
                BotStatus.COMPLETED -> Color(0xFFE8F5E9)
                BotStatus.RUNNING_STEPS,
                BotStatus.DOWNLOADING,
                BotStatus.INSTALLING,
                BotStatus.LAUNCHING_TARGET,
                BotStatus.SYNCING_CONFIG -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.surfaceVariant
            },
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                Text(
                    text = runtimeState.status.label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = runtimeState.currentStepDescription,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Chọn chặng bắt đầu (Chặng 1: từ đầu, Chặng 2: vào Roblox -> Anime Adventures -> Script -> Settings)
        Text(
            text = "Bắt đầu chạy từ:",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (startStage == 1) {
                Button(
                    onClick = { onStartStageChange(1) },
                    enabled = !runtimeState.isRunning,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    Text("Chặng 1 (Từ đầu)", fontSize = 13.sp)
                }
            } else {
                OutlinedButton(
                    onClick = { onStartStageChange(1) },
                    enabled = !runtimeState.isRunning,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    Text("Chặng 1 (Từ đầu)", fontSize = 13.sp)
                }
            }

            if (startStage == 2) {
                Button(
                    onClick = { onStartStageChange(2) },
                    enabled = !runtimeState.isRunning,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    Text("Chặng 2 (Vào game)", fontSize = 13.sp)
                }
            } else {
                OutlinedButton(
                    onClick = { onStartStageChange(2) },
                    enabled = !runtimeState.isRunning,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    Text("Chặng 2 (Vào game)", fontSize = 13.sp)
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Hàng nút điều khiển
        OutlinedButton(
            onClick = onSaveConfig,
            enabled = !runtimeState.isRunning,
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Lưu cấu hình")
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onStartBot,
                enabled = !runtimeState.isRunning,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp)
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Bắt đầu chạy", fontSize = 14.sp)
            }

            Button(
                onClick = onEmergencyStop,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = Color.White
                ),
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp)
            ) {
                Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Dừng khẩn cấp", fontSize = 14.sp)
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Nhật ký hoạt động (Live Log)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            TextButton(
                onClick = onClearLogs,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Xóa log")
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 180.dp, max = 280.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF12161F))
                .border(1.dp, Color(0xFF283042), RoundedCornerShape(10.dp))
                .padding(10.dp)
        ) {
            if (logs.isEmpty()) {
                Text(
                    text = "Chưa có nhật ký hoạt động. Nhấn \"Bắt đầu chạy\" để xem tiến trình tại đây.",
                    color = Color(0xFF8E9BB0),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(logs, key = { it.id }) { entry ->
                        val color = when (entry.level) {
                            LogLevel.INFO -> Color(0xFFD6E2F5)
                            LogLevel.SUCCESS -> Color(0xFF69F0AE)
                            LogLevel.WARN -> Color(0xFFFFD54F)
                            LogLevel.ERROR -> Color(0xFFFF8A80)
                        }
                        Text(
                            text = "[${entry.timestamp}] ${entry.message}",
                            color = color,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}
