package com.example.floatingdict

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.floatingdict.ui.theme.MyApplicationTheme
import kotlinx.coroutines.delay

// 主界面改为“背词卡片 ↔ 四六级造句”左右翻页双卡片结构，当前学习词由 HomeStudyState 共享。
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 主界面造句实战需要网络层读取 SharedPreferences 中的 API Key。
        DeepSeekApiClient.initialize(applicationContext)
        enableEdgeToEdge()
        setContent {
            MyApplicationTheme {
                FloatingDictApp()
            }
        }
    }
}

@Composable
private fun FloatingDictApp() {
    val context = LocalContext.current
    val repository = remember(context) { SavedWordRepository.create(context) }
    // 全应用共用一份 TTS，随主界面生命周期释放底层语音服务。
    val ttsManager = remember(context) {
        TtsManager(context.applicationContext) { message ->
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
    DisposableEffect(Unit) {
        onDispose { ttsManager.release() }
    }

    // 当前学习词状态在 MainActivity 对应的主界面组合内持有，背词页与造句页共用同一个词。
    val studyState = remember { HomeStudyState() }
    val savedWords by repository.observeAll()
        .collectAsStateWithLifecycle(initialValue = emptyList())

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            TopConfigCard(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
            HomeStudyArea(
                repository = repository,
                savedWords = savedWords,
                state = studyState,
                onSpeak = ttsManager::speak,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 16.dp)
            )
        }
    }
}

/**
 * 顶部状态与配置卡片：实时检测悬浮窗/无障碍权限，提供系统设置跳转与 API Key 保存。
 */
@Composable
private fun TopConfigCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current

    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var accessibilityState by remember {
        mutableStateOf(CommentAccessibilityService.getServiceState(context))
    }
    var ignoringBatteryOptimizations by remember {
        mutableStateOf(context.isIgnoringBatteryOptimizations())
    }
    var hasNotificationPermission by remember {
        mutableStateOf(context.hasNotificationPermission())
    }
    var apiKeyInput by rememberSaveable { mutableStateOf(ApiKeyStore.getStoredKey(context)) }
    var effectiveApiKey by remember { mutableStateOf(ApiKeyStore.effectiveKey(context)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        // 用户从系统权限页返回时重新读取，确保各权限状态实时刷新。
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPermission = Settings.canDrawOverlays(context)
                accessibilityState = CommentAccessibilityService.getServiceState(context)
                ignoringBatteryOptimizations = context.isIgnoringBatteryOptimizations()
                hasNotificationPermission = context.hasNotificationPermission()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // 开关已开但服务尚未连上时轮询，等 onServiceConnected 后自动切到“已连接”，不要求用户重开。
    LaunchedEffect(accessibilityState) {
        while (accessibilityState == AccessibilityServiceState.CONNECTING) {
            delay(500)
            accessibilityState = CommentAccessibilityService.getServiceState(context)
        }
    }

    // 通知权限被拒绝不影响悬浮窗核心功能，因此无论结果如何都启动前台服务。
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted
        startFloatingOverlayService(context)
        val message = if (granted) {
            "悬浮助手已开启，请切换到其他 App 测试"
        } else {
            "悬浮助手已开启；通知权限未授予，通知可能不可见"
        }
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    ElevatedCard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            PermissionStatusRow(
                title = "悬浮窗权限",
                granted = hasOverlayPermission,
                onOpenSettings = { openOverlayPermissionSettings(context) }
            )
            Spacer(modifier = Modifier.height(8.dp))
            AccessibilityStatusRow(
                state = accessibilityState,
                onOpenSettings = { openAccessibilitySettings(context) }
            )
            Spacer(modifier = Modifier.height(8.dp))
            BatteryOptimizationRow(
                ignoring = ignoringBatteryOptimizations,
                onRequestWhitelist = { requestIgnoreBatteryOptimizations(context) }
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "澎湃 OS / MIUI 防断连：设置 → 应用设置 → 应用管理 → 悬浮词典 → 省电策略选「无限制」，" +
                    "并在「自启动」里允许自启动；最近任务界面下拉锁定本 App，减少无障碍服务被系统清理。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 10.dp),
                color = MaterialTheme.colorScheme.outlineVariant
            )

            Text(
                text = "DeepSeek API Key",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(text = "输入 API Key") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation()
                )
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = {
                        ApiKeyStore.save(context, apiKeyInput)
                        apiKeyInput = apiKeyInput.trim()
                        effectiveApiKey = ApiKeyStore.effectiveKey(context)
                        val message = if (effectiveApiKey.isBlank()) {
                            "API Key 为空，词卡解析将不可用"
                        } else {
                            "API Key 已保存"
                        }
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text(text = "保存")
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (effectiveApiKey.isBlank()) {
                    DeepSeekConfig.MISSING_API_KEY_MESSAGE
                } else {
                    "API Key 已配置（仅保存在本机，用于词卡解析与四六级造句）"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (effectiveApiKey.isBlank()) {
                    MaterialTheme.colorScheme.error
                } else {
                    Color(0xFF2E7D32)
                }
            )

            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = {
                    when {
                        !Settings.canDrawOverlays(context) -> {
                            Toast.makeText(
                                context,
                                "请先在系统设置中允许悬浮窗权限",
                                Toast.LENGTH_SHORT
                            ).show()
                            openOverlayPermissionSettings(context)
                        }

                        !context.hasNotificationPermission() -> {
                            notificationPermissionLauncher.launch(
                                Manifest.permission.POST_NOTIFICATIONS
                            )
                        }

                        else -> {
                            startFloatingOverlayService(context)
                            Toast.makeText(
                                context,
                                "悬浮助手已开启，请切换到其他 App 测试",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "开启悬浮助手",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun PermissionStatusRow(
    title: String,
    granted: Boolean,
    onOpenSettings: () -> Unit
) {
    val statusColor = if (granted) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(statusColor)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = if (granted) "已开启" else "未开启",
                style = MaterialTheme.typography.labelSmall,
                color = statusColor,
                fontWeight = FontWeight.SemiBold
            )
        }
        OutlinedButton(
            onClick = onOpenSettings,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Text(text = if (granted) "去设置" else "去开启")
        }
    }
}

// 无障碍服务三态展示：未开启引导去设置；开关已开但服务未连上时提示“正在连接”，不提示重开。
@Composable
private fun AccessibilityStatusRow(
    state: AccessibilityServiceState,
    onOpenSettings: () -> Unit
) {
    val statusColor = when (state) {
        AccessibilityServiceState.CONNECTED -> Color(0xFF2E7D32)
        AccessibilityServiceState.CONNECTING -> Color(0xFFF9A825)
        AccessibilityServiceState.DISABLED -> MaterialTheme.colorScheme.error
    }
    val statusText = when (state) {
        AccessibilityServiceState.CONNECTED -> "已开启"
        AccessibilityServiceState.CONNECTING -> "无障碍正在连接，请稍候"
        AccessibilityServiceState.DISABLED -> "未开启"
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(statusColor)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = "无障碍服务", style = MaterialTheme.typography.titleSmall)
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelSmall,
                color = statusColor,
                fontWeight = FontWeight.SemiBold
            )
        }
        OutlinedButton(
            onClick = onOpenSettings,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Text(text = if (state == AccessibilityServiceState.DISABLED) "去开启" else "去设置")
        }
    }
}

@Composable
private fun BatteryOptimizationRow(
    ignoring: Boolean,
    onRequestWhitelist: () -> Unit
) {
    val statusColor = if (ignoring) Color(0xFF2E7D32) else Color(0xFFF9A825)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(statusColor)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = "省电白名单", style = MaterialTheme.typography.titleSmall)
            Text(
                text = if (ignoring) "已忽略电池优化" else "未加入白名单，无障碍可能被系统频繁断开",
                style = MaterialTheme.typography.labelSmall,
                color = statusColor,
                fontWeight = FontWeight.SemiBold
            )
        }
        if (!ignoring) {
            OutlinedButton(
                onClick = onRequestWhitelist,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(text = "去设置")
            }
        }
    }
}

private fun Context.isIgnoringBatteryOptimizations(): Boolean {
    val powerManager = getSystemService(PowerManager::class.java) ?: return false
    return powerManager.isIgnoringBatteryOptimizations(packageName)
}

private fun requestIgnoreBatteryOptimizations(context: Context) {
    val packageUri = Uri.parse("package:${context.packageName}")
    val requestIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
    try {
        context.startActivity(requestIntent)
    } catch (error: Exception) {
        // 个别 ROM 不支持直接弹请求框，退回到电池优化列表让用户手动勾选。
        try {
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (fallbackError: Exception) {
            Toast.makeText(
                context,
                "无法打开电池优化设置，请手动在系统设置中允许",
                Toast.LENGTH_SHORT
            ).show()
        }
    }
}

private fun Context.hasNotificationPermission(): Boolean {
    return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
}

private fun openOverlayPermissionSettings(context: Context) {
    val packageUri = Uri.parse("package:${context.packageName}")
    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri)
    context.startActivity(intent)
}

private fun openAccessibilitySettings(context: Context) {
    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
}

private fun startFloatingOverlayService(context: Context) {
    ContextCompat.startForegroundService(
        context,
        Intent(context, FloatingOverlayService::class.java)
    )
}
