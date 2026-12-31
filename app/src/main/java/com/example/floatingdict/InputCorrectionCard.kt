package com.example.floatingdict

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException

private const val NO_CHANGE_TEXT = "无需修改"

/**
 * 输入纠错卡片：轻点悬浮球检测聚焦输入框后弹出的结果卡片。
 *
 * 卡片窗口由 FloatingOverlayService 以 FLAG_NOT_FOCUSABLE 方式承载，
 * 所以展示期间原 App 输入框保持聚焦，写回文本不需要重新点击输入框。
 */
@Composable
fun InputCorrectionCard(
    originalText: String,
    onClose: () -> Unit,
    onWriteText: (String) -> Boolean,
    modifier: Modifier = Modifier
) {
    var retryCount by remember { mutableStateOf(0) }
    var state by remember { mutableStateOf<CorrectionUiState>(CorrectionUiState.Loading) }

    // 检测带进程内缓存，同一句重复轻点不会重复计费；失败后由“重试”递增计数重新发起。
    LaunchedEffect(originalText, retryCount) {
        state = CorrectionUiState.Loading
        state = try {
            CorrectionUiState.Ready(DeepSeekApiClient.correctInputText(originalText.trim()))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            CorrectionUiState.Failed(error.message ?: "纠错失败，请重试")
        }
    }

    Card(
        modifier = modifier.fillMaxSize(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 10.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "输入纠错",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "轻点悬浮球 · DeepSeek 纠错",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onClose) {
                    Text(
                        text = "×",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))

            when (val current = state) {
                CorrectionUiState.Loading -> {
                    Text(
                        text = "正在纠错这句英文...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                is CorrectionUiState.Failed -> {
                    CorrectionErrorBlock(
                        message = current.message,
                        onRetry = { retryCount++ }
                    )
                }

                is CorrectionUiState.Ready -> {
                    CorrectionResult(
                        correction = current.correction,
                        originalText = originalText,
                        onWriteText = onWriteText
                    )
                }
            }
        }
    }
}

@Composable
private fun CorrectionResult(
    correction: InputCorrection,
    originalText: String,
    onWriteText: (String) -> Boolean
) {
    val noChange = correction.corrected.isBlank() ||
        correction.corrected.trim() == NO_CHANGE_TEXT
    // 全对时只给一句确认，不展示各分块和写回按钮。
    if (noChange && correction.literalNotes.isEmpty()) {
        CorrectionHintBlock(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        ) {
            Text(
                text = "✓ 没问题，这句可以直接发",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (correction.literalReading.isNotBlank()) {
            CorrectionHintBlock(title = "翻译起来像：") {
                Text(
                    text = correction.literalReading,
                    style = MaterialTheme.typography.bodyMedium,
                    lineHeight = 22.sp
                )
            }
        }

        if (correction.literalNotes.isNotEmpty()) {
            CorrectionHintBlock(title = "哪里怪了：") {
                correction.literalNotes.forEach { note ->
                    Text(
                        text = "· $note",
                        modifier = Modifier.padding(top = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 20.sp
                    )
                }
            }
        }

        if (correction.corrected.isNotBlank()) {
            CorrectionHintBlock(title = "修正版：") {
                BoldMarkedText(
                    text = correction.corrected,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        if (correction.summary.isNotBlank()) {
            CorrectionHintBlock(title = "一句话总结：") {
                Text(
                    text = correction.summary,
                    style = MaterialTheme.typography.bodyMedium,
                    lineHeight = 22.sp
                )
            }
        }

        if (!noChange) {
            CorrectionActions(
                originalText = originalText,
                correctedRaw = correction.corrected,
                onWriteText = onWriteText
            )
        }
    }
}

/**
 * 写回/撤销/复制按钮区，四种状态互斥：
 * 未写回（一键纠正）→ 已写回（显示“已写回”+“撤销”）；
 * 目标 App 拒绝无障碍写文本时降级为“复制修正版”。
 */
@Composable
private fun CorrectionActions(
    originalText: String,
    correctedRaw: String,
    onWriteText: (String) -> Boolean
) {
    val context = LocalContext.current
    var writtenBack by remember(correctedRaw) { mutableStateOf(false) }
    var fallbackCopy by remember(correctedRaw) { mutableStateOf(false) }
    val plainCorrected = remember(correctedRaw) { stripBoldMarks(correctedRaw) }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        when {
            writtenBack -> {
                Text(
                    text = "已写回",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                OutlinedButton(
                    onClick = {
                        val restored = try {
                            onWriteText(originalText)
                        } catch (error: Exception) {
                            false
                        }
                        if (restored) {
                            writtenBack = false
                            Toast.makeText(context, "已撤销，恢复原文", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "无法写回原输入框", Toast.LENGTH_SHORT).show()
                        }
                    }
                ) {
                    Text(text = "撤销")
                }
            }

            fallbackCopy -> {
                Button(
                    onClick = {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        clipboard?.setPrimaryClip(
                            ClipData.newPlainText("修正版英文", plainCorrected)
                        )
                        Toast.makeText(
                            context,
                            "已复制修正版，去输入框粘贴吧",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                ) {
                    Text(text = "复制修正版")
                }
            }

            else -> {
                Button(
                    onClick = {
                        // 写回的一定是去掉 ** 加粗标记后的纯文本。
                        val applied = try {
                            onWriteText(plainCorrected)
                        } catch (error: Exception) {
                            false
                        }
                        if (applied) {
                            writtenBack = true
                        } else {
                            fallbackCopy = true
                            Toast.makeText(
                                context,
                                "该输入框不支持自动写回，已切换为复制修正版",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                ) {
                    Text(text = "一键纠正")
                }
            }
        }
    }
}

@Composable
private fun CorrectionHintBlock(
    title: String? = null,
    containerColor: androidx.compose.ui.graphics.Color =
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = containerColor
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            if (title != null) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
            }
            content()
        }
    }
}

// 沿用 CetPracticePanel 的错误块风格：errorContainer 半透明底 + 重试按钮。
@Composable
private fun CorrectionErrorBlock(
    message: String,
    onRetry: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                lineHeight = 22.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(onClick = onRetry) {
                Text(text = "重试")
            }
        }
    }
}

private sealed interface CorrectionUiState {
    data class Ready(val correction: InputCorrection) : CorrectionUiState
    data class Failed(val message: String) : CorrectionUiState
    data object Loading : CorrectionUiState
}

// 写回输入框前去掉 ** 加粗标记，并清理首尾空白。
private fun stripBoldMarks(raw: String): String = raw.replace("**", "").trim()
