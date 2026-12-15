package com.example.floatingdict

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 生词本与简易复习页。
 * 数据来自 Room Flow，收藏/删除/复习状态变更会自动刷新列表。
 */
@Composable
fun WordBookScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val repository = remember(context) { VocabRepository.create(context) }
    val vocabList by repository.observeAll()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()

    // 页面级 TTS 与页面同生命周期，离开生词本时立即释放底层语音服务。
    val ttsManager = remember {
        TtsManager(context.applicationContext) { message ->
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
    DisposableEffect(Unit) {
        onDispose { ttsManager.release() }
    }

    var reviewing by remember { mutableStateOf(false) }
    var reviewQueue by remember { mutableStateOf<List<VocabEntity>>(emptyList()) }
    var reviewIndex by remember { mutableIntStateOf(0) }

    val startReview = {
        reviewQueue = vocabList.sortedWith(
            compareBy<VocabEntity> { it.proficiency }.thenBy { it.createdAt }
        )
        reviewIndex = 0
        reviewing = true
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                        MaterialTheme.colorScheme.surface
                    )
                )
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) {
                    Text(text = "返回")
                }
                Text(
                    text = "生词本",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                if (reviewing) {
                    TextButton(onClick = { reviewing = false }) {
                        Text(text = "词汇列表")
                    }
                } else {
                    Button(
                        onClick = startReview,
                        enabled = vocabList.isNotEmpty()
                    ) {
                        Text(text = "开始复习")
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            if (reviewing) {
                ReviewSection(
                    queue = reviewQueue,
                    index = reviewIndex,
                    onSpeak = ttsManager::speak,
                    onMastered = { entity ->
                        scope.runSafely(context) {
                            repository.markMastered(entity)
                            reviewIndex++
                        }
                    },
                    onNeedsReview = { entity ->
                        scope.runSafely(context) {
                            repository.markNeedsReview(entity)
                            reviewIndex++
                        }
                    },
                    onRestart = startReview
                )
            } else {
                VocabList(
                    items = vocabList,
                    onSpeak = ttsManager::speak,
                    onMastered = { entity ->
                        scope.runSafely(context) { repository.markMastered(entity) }
                    },
                    onNeedsReview = { entity ->
                        scope.runSafely(context) { repository.markNeedsReview(entity) }
                    },
                    onDelete = { entity ->
                        scope.runSafely(context) { repository.delete(entity) }
                    }
                )
            }
        }
    }
}

@Composable
private fun VocabList(
    items: List<VocabEntity>,
    onSpeak: (String) -> Unit,
    onMastered: (VocabEntity) -> Unit,
    onNeedsReview: (VocabEntity) -> Unit,
    onDelete: (VocabEntity) -> Unit
) {
    if (items.isEmpty()) {
        EmptyHint("还没有生词。切到其他 App，把悬浮球拖到英文评论上松手，解析后即可收藏。")
        return
    }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 24.dp)
    ) {
        items(items, key = { it.id }) { entity ->
            VocabItemCard(
                entity = entity,
                onSpeak = { onSpeak(entity.word) },
                onMastered = { onMastered(entity) },
                onNeedsReview = { onNeedsReview(entity) },
                onDelete = { onDelete(entity) }
            )
        }
    }
}

@Composable
private fun VocabItemCard(
    entity: VocabEntity,
    onSpeak: () -> Unit,
    onMastered: () -> Unit,
    onNeedsReview: () -> Unit,
    onDelete: () -> Unit
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entity.word,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "熟练度 ${entity.proficiency}/${VocabRepository.MAX_PROFICIENCY} · " +
                            "复习 ${entity.reviewCount} 次",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    onClick = onSpeak,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(text = "朗读")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = entity.meaning,
                style = MaterialTheme.typography.bodyMedium,
                lineHeight = 20.sp
            )

            if (entity.phonetic.isNotBlank()) {
                Text(
                    text = entity.phonetic,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (entity.synonyms.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "同义替换：${entity.synonyms}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (entity.sourceSentence.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "例句：${entity.sourceSentence}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDelete) {
                    Text(
                        text = "删除",
                        color = MaterialTheme.colorScheme.error
                    )
                }
                TextButton(onClick = onNeedsReview) {
                    Text(text = "需复习")
                }
                TextButton(onClick = onMastered) {
                    Text(text = "已掌握")
                }
            }
        }
    }
}

@Composable
private fun ReviewSection(
    queue: List<VocabEntity>,
    index: Int,
    onSpeak: (String) -> Unit,
    onMastered: (VocabEntity) -> Unit,
    onNeedsReview: (VocabEntity) -> Unit,
    onRestart: () -> Unit
) {
    if (queue.isEmpty()) {
        EmptyHint("当前没有可复习的生词。")
        return
    }

    val current = queue.getOrNull(index)
    if (current == null) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(48.dp))
            Text(
                text = "本轮复习完成",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "已复习 ${queue.size} 个词条",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(20.dp))
            Button(onClick = onRestart) {
                Text(text = "重新开始")
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
    ) {
        Text(
            text = "复习卡片 ${index + 1}/${queue.size}",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(10.dp))

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = current.word,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = current.meaning,
                    style = MaterialTheme.typography.bodyLarge,
                    lineHeight = 24.sp
                )

                if (current.phonetic.isNotBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = current.phonetic,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (current.synonyms.isNotBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "同义替换：${current.synonyms}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (current.sourceSentence.isNotBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "例句：${current.sourceSentence}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 20.sp
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(onClick = { onSpeak(current.word) }) {
                        Text(text = "朗读")
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { onNeedsReview(current) }) {
                        Text(text = "需复习")
                    }
                    Button(onClick = { onMastered(current) }) {
                        Text(text = "已掌握")
                    }
                }
            }
        }
    }
}

/**
 * 数据库异常（磁盘满、数据库损坏等）只提示失败，不让未捕获异常冒泡崩溃界面。
 */
private fun CoroutineScope.runSafely(context: Context, action: suspend () -> Unit) {
    launch {
        try {
            action()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Toast.makeText(context, "生词本操作失败，请重试", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun EmptyHint(text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
