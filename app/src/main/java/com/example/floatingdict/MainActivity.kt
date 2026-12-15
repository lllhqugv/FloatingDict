package com.example.floatingdict

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.floatingdict.ui.theme.MyApplicationTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MyApplicationTheme {
                var showWordBook by rememberSaveable { mutableStateOf(false) }
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    if (showWordBook) {
                        WordBookScreen(
                            onBack = { showWordBook = false },
                            modifier = Modifier.padding(innerPadding)
                        )
                    } else {
                        AssistantHomeScreen(
                            onOpenWordBook = { showWordBook = true },
                            modifier = Modifier.padding(innerPadding)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantHomeScreen(
    onOpenWordBook: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasNotificationPermission by remember {
        mutableStateOf(context.hasNotificationPermission())
    }
    var hasAccessibilityPermission by remember {
        mutableStateOf(CommentAccessibilityService.isServiceEnabled())
    }
    // 仅用于在页面上给出“已启动”反馈，不承担服务状态管理。
    var serviceStarted by rememberSaveable { mutableStateOf(false) }

    // API Key 保存在本机 SharedPreferences，界面只显示掩码输入框，不回显明文。
    var apiKeyInput by rememberSaveable { mutableStateOf(ApiKeyStore.getStoredKey(context)) }
    var effectiveApiKey by remember { mutableStateOf(ApiKeyStore.effectiveKey(context)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        // 用户从系统权限页返回时重新读取，确保悬浮窗和无障碍两个状态同步刷新。
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPermission = Settings.canDrawOverlays(context)
                hasNotificationPermission = context.hasNotificationPermission()
                hasAccessibilityPermission = CommentAccessibilityService.isServiceEnabled()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // 通知权限被拒绝不影响悬浮窗核心功能，因此无论结果如何都启动前台服务。
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted
        startFloatingOverlayService(context)
        serviceStarted = true
        val message = if (granted) {
            "悬浮助手已开启，请切换到其他 App 测试"
        } else {
            "悬浮助手已开启；通知权限未授予，通知可能不可见"
        }
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        MaterialTheme.colorScheme.surface
                    )
                )
            )
    ) {
        // 首页内容较多（权限卡 + 缺 Key 提示 + 多个按钮），小屏允许滚动避免按钮被挤出屏幕。
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            AssistantBadge()

            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = "悬浮词卡助手",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "拖动悬浮球，松手查看外文评论的语境词卡",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(28.dp))
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                    PermissionRow(
                        title = "悬浮窗权限",
                        description = "用于在其他 App 上方显示悬浮球与词卡",
                        granted = hasOverlayPermission
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 14.dp),
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    PermissionRow(
                        title = "通知权限",
                        description = "用于展示前台服务的常驻通知",
                        granted = hasNotificationPermission
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 14.dp),
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    PermissionRow(
                        title = "无障碍抓词权限",
                        description = "用于读取屏幕上的英文评论以进行划词学习",
                        granted = hasAccessibilityPermission
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
                    Text(
                        text = "API Key 设置",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (effectiveApiKey.isBlank()) {
                            DeepSeekConfig.MISSING_API_KEY_MESSAGE
                        } else {
                            "已配置 API Key（仅保存在本机，用于词卡解析）"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (effectiveApiKey.isBlank()) {
                            MaterialTheme.colorScheme.error
                        } else {
                            Color(0xFF2E7D32)
                        }
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = apiKeyInput,
                        onValueChange = { apiKeyInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(text = "DeepSeek API Key") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                    ) {
                        OutlinedButton(
                            onClick = {
                                ApiKeyStore.clear(context)
                                apiKeyInput = ""
                                effectiveApiKey = ApiKeyStore.effectiveKey(context)
                                Toast.makeText(
                                    context,
                                    "已清除本机保存的 API Key",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        ) {
                            Text(text = "清除")
                        }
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
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            OutlinedButton(
                onClick = { openAccessibilitySettings(context) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Text(
                    text = "开启无障碍服务",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(modifier = Modifier.height(20.dp))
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
                            serviceStarted = true
                            Toast.makeText(
                                context,
                                "悬浮助手已开启，请切换到其他 App 测试",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text(
                    text = "开启悬浮助手",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            OutlinedButton(
                onClick = onOpenWordBook,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Text(
                    text = "生词本与复习",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = if (serviceStarted) {
                    "悬浮球已启动：切到其他 App，把悬浮球拖到英文评论上松手即可抓词。"
                } else {
                    "悬浮窗用于显示悬浮球；无障碍抓词权限用于读取评论文字。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun AssistantBadge() {
    Box(
        modifier = Modifier
            .size(88.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center
    ) {
        val crosshairColor = MaterialTheme.colorScheme.onPrimary
        Canvas(modifier = Modifier.size(48.dp)) {
            val stroke = 2.dp.toPx()
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = size.minDimension / 2f - stroke
            drawCircle(color = crosshairColor, radius = radius, style = Stroke(width = stroke))
            drawCircle(color = crosshairColor, radius = radius * 0.38f, style = Stroke(width = stroke))
            drawLine(
                color = crosshairColor,
                start = Offset(center.x, 0f),
                end = Offset(center.x, size.height * 0.22f),
                strokeWidth = stroke
            )
            drawLine(
                color = crosshairColor,
                start = Offset(center.x, size.height * 0.78f),
                end = Offset(center.x, size.height),
                strokeWidth = stroke
            )
            drawLine(
                color = crosshairColor,
                start = Offset(0f, center.y),
                end = Offset(size.width * 0.22f, center.y),
                strokeWidth = stroke
            )
            drawLine(
                color = crosshairColor,
                start = Offset(size.width * 0.78f, center.y),
                end = Offset(size.width, center.y),
                strokeWidth = stroke
            )
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    description: String,
    granted: Boolean
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(
                    if (granted) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error
                )
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = if (granted) "已开启" else "未开启",
            style = MaterialTheme.typography.labelMedium,
            color = if (granted) Color(0xFF2E7D32) else MaterialTheme.colorScheme.error,
            fontWeight = FontWeight.SemiBold
        )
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
