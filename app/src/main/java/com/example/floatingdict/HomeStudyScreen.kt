package com.example.floatingdict

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// 生词本为空时兜底的四六级高频核心词，保证造句页随时可练。
internal val FALLBACK_CET_WORDS = listOf(
    "environment",
    "opportunity",
    "challenge",
    "tradition",
    "technology",
    "experience",
    "development",
    "communicate",
    "benefit",
    "culture"
)

/**
 * 主界面共享的“当前学习词”状态。
 *
 * 背词卡片翻词、生词本列表点选都会更新这里的 activeStudyWord，
 * 右侧造句页直接读取同一个词作为目标词，保证“刚看词，翻页就能造句”。
 * 生词本为空时 activeStudyWord 为 null，背词页展示引导空状态，造句页改用兜底高频词。
 */
class HomeStudyState {
    var activeStudyWord: SavedWordEntity? by mutableStateOf(null)
        private set

    fun select(word: SavedWordEntity) {
        activeStudyWord = word
    }

    /**
     * 生词本 Flow 变化后同步选中项：同一 id 更新为最新数据；
     * 当前词被删除或尚未选词时回退到列表第一项，列表为空则置空。
     */
    fun syncWithSavedWords(words: List<SavedWordEntity>) {
        val current = activeStudyWord
        if (current == null) {
            activeStudyWord = words.firstOrNull()
            return
        }
        activeStudyWord = words.firstOrNull { it.id == current.id } ?: words.firstOrNull()
    }

    /**
     * 按生词本顺序前后切换当前学习词，越界时停在边界。
     */
    fun moveBy(offset: Int, words: List<SavedWordEntity>) {
        if (words.isEmpty()) return
        val currentIndex = words.indexOfFirst { it.id == activeStudyWord?.id }
        val baseIndex = if (currentIndex >= 0) currentIndex else 0
        val targetIndex = (baseIndex + offset).coerceIn(0, words.lastIndex)
        activeStudyWord = words[targetIndex]
    }
}

/**
 * 主界面核心学习区：页签 + 左右可滑动双页卡片（背词卡片 / 四六级造句）+ 可折叠生词本列表。
 */
@Composable
fun HomeStudyArea(
    repository: SavedWordRepository,
    savedWords: List<SavedWordEntity>,
    state: HomeStudyState,
    onSpeak: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // 造句会话缓存挂在主界面学习区级，左右翻页或切换生词都不会丢失题目/草稿/批改结果。
    val practiceController = remember { CetPracticeController() }
    DisposableEffect(Unit) {
        onDispose { practiceController.clear() }
    }

    LaunchedEffect(savedWords) {
        state.syncWithSavedWords(savedWords)
    }

    val pagerState = rememberPagerState(initialPage = 0) { STUDY_PAGE_COUNT }
    val isSentencePage = pagerState.currentPage == STUDY_PAGE_INDEX_SENTENCE
    val activeWord = state.activeStudyWord

    // 生词本为空时造句页使用兜底高频词；换一题可随机切到另一个兜底词。
    var fallbackWord by rememberSaveable { mutableStateOf(FALLBACK_CET_WORDS.random()) }
    val practiceTargetWord = activeWord?.word ?: fallbackWord

    var wordBookExpanded by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }

    val activeIndex = savedWords.indexOfFirst { it.id == activeWord?.id }

    val deleteWord: (SavedWordEntity) -> Unit = { target ->
        scope.launch {
            try {
                repository.delete(target)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Toast.makeText(context, "删除失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    Column(modifier = modifier) {
        StudyPageTabs(
            currentPage = pagerState.currentPage,
            onSelectPage = { page ->
                scope.launch { pagerState.animateScrollToPage(page) }
            }
        )
        Spacer(modifier = Modifier.height(8.dp))

        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) { page ->
            if (page == STUDY_PAGE_INDEX_WORD) {
                WordStudyCardPage(
                    word = activeWord,
                    indexText = if (activeWord != null && activeIndex >= 0) {
                        "${activeIndex + 1} / ${savedWords.size}"
                    } else {
                        null
                    },
                    canGoPrev = activeIndex > 0,
                    canGoNext = activeIndex >= 0 && activeIndex < savedWords.lastIndex,
                    onPrev = { state.moveBy(-1, savedWords) },
                    onNext = { state.moveBy(1, savedWords) },
                    onSpeak = onSpeak,
                    onDelete = activeWord?.let { target -> { deleteWord(target) } }
                )
            } else {
                CetPracticePanel(
                    targetWord = practiceTargetWord,
                    active = isSentencePage,
                    onPickAnotherWord = if (activeWord == null) {
                        {
                            val candidates = FALLBACK_CET_WORDS.filter { it != fallbackWord }
                            if (candidates.isNotEmpty()) {
                                fallbackWord = candidates.random()
                                true
                            } else {
                                false
                            }
                        }
                    } else {
                        // 已有当前学习词时，“换一题”只换该词的新题目，不更换目标词。
                        null
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = 8.dp),
                    missingWordHint = "请先在背词卡片选择或录入一个单词",
                    controller = practiceController
                )
            }
        }

        WordBookPanel(
            savedWords = savedWords,
            activeId = activeWord?.id,
            query = query,
            onQueryChange = { query = it },
            expanded = wordBookExpanded,
            onToggle = { wordBookExpanded = !wordBookExpanded },
            onSelect = { entity ->
                // 点选生词后立即设为当前学习词，并切回背词卡片展示词条。
                state.select(entity)
                wordBookExpanded = false
                scope.launch { pagerState.animateScrollToPage(STUDY_PAGE_INDEX_WORD) }
            },
            onDelete = deleteWord
        )
    }
}

private const val STUDY_PAGE_COUNT = 2
private const val STUDY_PAGE_INDEX_WORD = 0
private const val STUDY_PAGE_INDEX_SENTENCE = 1

@Composable
private fun StudyPageTabs(
    currentPage: Int,
    onSelectPage: (Int) -> Unit
) {
    val tabs = listOf("背词卡片" to STUDY_PAGE_INDEX_WORD, "四六级造句" to STUDY_PAGE_INDEX_SENTENCE)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        tabs.forEach { (label, page) ->
            val selected = currentPage == page
            val shape = RoundedCornerShape(50)
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clip(shape)
                    .clickable { onSelectPage(page) },
                shape = shape,
                color = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                }
            ) {
                Text(
                    text = label,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}

/**
 * 左页 / 页 1：沉浸式背词卡片。
 * 双层释义（当前语境义高亮 + 其他常用义灰字）、英文平替、抓词原句与 TTS 发音，支持前后翻词与移除。
 */
@Composable
private fun WordStudyCardPage(
    word: SavedWordEntity?,
    indexText: String?,
    canGoPrev: Boolean,
    canGoNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onSpeak: (String) -> Unit,
    onDelete: (() -> Unit)?
) {
    if (word == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "生词本还是空的",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "回到 TikTok，把悬浮球拖到英文评论上松手，点选单词后点击“记录关键词”即可收录。\n收录后在本页逐词刷背，右滑进入四六级造句页还能直接用这个词出题。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                lineHeight = 22.sp
            )
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 4.dp)
    ) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = word.word,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (word.phonetic.isNotBlank()) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = word.phonetic,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { onSpeak(word.word) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(text = "🔊")
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "当前语境义",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = word.contextMeaning,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            lineHeight = 24.sp
                        )
                    }
                }

                val otherMeanings = decodeOtherMeanings(word.otherMeanings)
                if (otherMeanings.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "其他常用义：" + otherMeanings.joinToString(" / "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 18.sp
                    )
                }

                if (word.simpleSynonym.isNotBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                    ) {
                        Text(
                            text = "英文平替：${word.simpleSynonym}",
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }

                if (word.originalSentence.isNotBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "原句语境",
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(
                                    onClick = { onSpeak(word.originalSentence) },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                                ) {
                                    Text(text = "🔊")
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = word.originalSentence,
                                style = MaterialTheme.typography.bodyMedium,
                                lineHeight = 22.sp
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = onPrev,
                enabled = canGoPrev,
                modifier = Modifier.weight(1f)
            ) {
                Text(text = "← 上一词")
            }
            if (indexText != null) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = indexText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            OutlinedButton(
                onClick = onNext,
                enabled = canGoNext,
                modifier = Modifier.weight(1f)
            ) {
                Text(text = "下一词 →")
            }
        }

        if (onDelete != null) {
            Spacer(modifier = Modifier.height(4.dp))
            TextButton(
                onClick = onDelete,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            ) {
                Text(
                    text = "从生词本移除",
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "右滑进入四六级造句，直接用当前词出题 →",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
    }
}

/**
 * 卡片下方的可折叠生词本面板：查看、搜索、点选切换当前学习词与删除。
 */
@Composable
private fun WordBookPanel(
    savedWords: List<SavedWordEntity>,
    activeId: Long?,
    query: String,
    onQueryChange: (String) -> Unit,
    expanded: Boolean,
    onToggle: () -> Unit,
    onSelect: (SavedWordEntity) -> Unit,
    onDelete: (SavedWordEntity) -> Unit
) {
    val filteredWords = remember(savedWords, query) {
        val keyword = query.trim().lowercase()
        if (keyword.isEmpty()) {
            savedWords
        } else {
            savedWords.filter { entity ->
                entity.word.lowercase().contains(keyword) ||
                    entity.contextMeaning.lowercase().contains(keyword)
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(
            modifier = Modifier.padding(bottom = 4.dp),
            color = MaterialTheme.colorScheme.outlineVariant
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "我的生词本（${savedWords.size}）",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = if (expanded) "收起列表" else "展开列表",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }

        if (expanded) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(text = "搜索单词或释义") },
                singleLine = true
            )
            Spacer(modifier = Modifier.height(6.dp))

            if (filteredWords.isEmpty()) {
                Text(
                    text = if (savedWords.isEmpty()) {
                        "生词本为空，暂无已收录单词"
                    } else {
                        "没有找到匹配“$query”的单词"
                    },
                    modifier = Modifier.padding(vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(filteredWords, key = { it.id }) { entity ->
                        val selected = entity.id == activeId
                        val shape = RoundedCornerShape(10.dp)
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .clickable { onSelect(entity) },
                            shape = shape,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = entity.word,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        }
                                    )
                                    Text(
                                        text = entity.contextMeaning,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                TextButton(onClick = { onDelete(entity) }) {
                                    Text(
                                        text = "删除",
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}
