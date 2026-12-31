package com.example.floatingdict

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val PAGE_COUNT = 2
private const val PRACTICE_PAGE_INDEX = 1
private const val SENTENCE_LOADING_TEXT = "正在分析整句顺译与关键词..."
private const val WORD_LOADING_TEXT = "正在查询该词在当前语境下的含义..."
private const val NATURAL_TRANSLATION_HINT = "先自己尝试理解，再展开对照整句口语意译"

/**
 * 词卡入口：未配置 API Key 时只展示配置指引，绝不发起请求，也绝不崩溃。
 * onPracticePageActive 用于通知悬浮窗宿主切换焦点状态（第 2 页需要弹出软键盘）。
 */
@Composable
fun WordCardContent(
    commentText: String,
    onClose: () -> Unit,
    onOpenMainApp: () -> Unit,
    onSpeak: (String) -> Unit,
    onSaveWord: suspend (WordDetail, String) -> Boolean,
    onPracticePageActive: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    // 用户在主界面保存的 Key 优先，其次回退到编译期内置 Key。
    val apiKey = remember { ApiKeyStore.effectiveKey(context) }
    if (apiKey.isBlank()) {
        MissingKeyCard(
            onClose = onClose,
            onOpenMainApp = onOpenMainApp,
            modifier = modifier
        )
        return
    }
    AnalysisWordCard(
        commentText = commentText,
        onClose = onClose,
        onSpeak = onSpeak,
        onSaveWord = onSaveWord,
        onPracticePageActive = onPracticePageActive,
        modifier = modifier
    )
}

@Composable
private fun MissingKeyCard(
    onClose: () -> Unit,
    onOpenMainApp: () -> Unit,
    modifier: Modifier
) {
    WordCardFrame(modifier = modifier) {
        CardHeader(onClose = onClose)
        Spacer(modifier = Modifier.height(20.dp))
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
        ) {
            Text(
                text = DeepSeekConfig.MISSING_API_KEY_MESSAGE,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                lineHeight = 22.sp
            )
        }
        Spacer(modifier = Modifier.height(18.dp))
        Text(
            text = "在主界面填写并保存 API Key 后，再拖拽悬浮球到英文评论上松手即可自动分析。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 20.sp
        )
        Spacer(modifier = Modifier.height(20.dp))
        Button(
            onClick = onOpenMainApp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = "返回主界面填写 API Key")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnalysisWordCard(
    commentText: String,
    onClose: () -> Unit,
    onSpeak: (String) -> Unit,
    onSaveWord: suspend (WordDetail, String) -> Boolean,
    onPracticePageActive: (Boolean) -> Unit,
    modifier: Modifier
) {
    val tokens = remember(commentText) { buildWordTokens(commentText) }

    // 句子分析每次抓取新评论自动触发；失败后由“重试”按钮递增计数器重新发起。
    var sentenceRetry by remember { mutableStateOf(0) }
    var sentenceState by remember { mutableStateOf<SentenceUiState>(SentenceUiState.Loading) }
    LaunchedEffect(commentText, sentenceRetry) {
        sentenceState = SentenceUiState.Loading
        sentenceState = try {
            SentenceUiState.Ready(DeepSeekApiClient.analyzeComment(commentText))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            SentenceUiState.Failed(error.message ?: "整句分析失败，请重试")
        }
    }

    val analysis = (sentenceState as? SentenceUiState.Ready)?.result

    // 整句分析已预提取了完整关键词词条，这里按完整词/短语做小写映射：点中时直接复用，不再请求。
    val preExtractedDetails = remember(analysis) {
        analysis?.keyWords.orEmpty().associateBy { normalizeLookupKey(it.word) }
    }

    // 关键词按“单词”展开后做小写匹配，多词短语（如 figure out）的每个组成词都会高亮。
    val highlightTerms = remember(analysis) {
        if (analysis == null) emptySet() else buildKeywordTermSet(analysis.keyWords.map { it.word })
    }

    // 选区用起止下标表示，支持单击选词与相邻合并成短语；-1 表示未选中。
    var selectedStart by rememberSaveable { mutableStateOf(-1) }
    var selectedEnd by rememberSaveable { mutableStateOf(-1) }
    var selectedPhrase by rememberSaveable { mutableStateOf<String?>(null) }
    var naturalTranslationExpanded by rememberSaveable { mutableStateOf(false) }

    // 查词跟随选区变化自动触发：预提取关键词秒显，其余单词走 lookupWordInContext（带 LruCache）。
    var wordRetry by remember { mutableStateOf(0) }
    var wordState by remember { mutableStateOf<WordUiState>(WordUiState.Idle) }
    LaunchedEffect(selectedPhrase, wordRetry) {
        val phrase = selectedPhrase
        if (phrase == null) {
            wordState = WordUiState.Idle
            return@LaunchedEffect
        }
        preExtractedDetails[normalizeLookupKey(phrase)]?.let { detail ->
            wordState = WordUiState.Ready(detail)
            return@LaunchedEffect
        }
        wordState = WordUiState.Loading
        wordState = try {
            WordUiState.Ready(
                DeepSeekApiClient.lookupWordInContext(
                    word = phrase,
                    fullSentence = commentText
                )
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            WordUiState.Failed(error.message ?: "词义查询失败，请重试")
        }
    }

    // 双页结构：第 1 页释义与顺译，第 2 页四六级造句实战（按需懒加载）。
    // 第 2 页的会话状态提升到词卡级：HorizontalPager 滑回第 1 页会销毁第 2 页组合，
    // 控制器挂在词卡上才能让题目/草稿/批改缓存跨翻页保留。
    val practiceController = remember { CetPracticeController() }
    val pagerState = rememberPagerState(initialPage = 0) { PAGE_COUNT }
    val isPracticePage = pagerState.currentPage == PRACTICE_PAGE_INDEX
    LaunchedEffect(isPracticePage) {
        onPracticePageActive(isPracticePage)
    }
    // 词卡关闭导致组合销毁时，务必通知宿主恢复非焦点窗口，防止悬浮窗抢焦点；
    // 同时取消第 2 页在途请求并清空本次抓词的临时会话缓存。
    DisposableEffect(Unit) {
        onDispose {
            onPracticePageActive(false)
            practiceController.clear()
        }
    }
    val scope = rememberCoroutineScope()

    // 第 2 页的考察目标词 = 第 1 页当前已展示释义的词条。
    val practiceTargetWord = (wordState as? WordUiState.Ready)?.detail?.word

    val onTokenClick: (Int) -> Unit = { index ->
        val token = tokens.getOrNull(index)
        if (token != null && token.lookup.isNotEmpty()) {
            val clickedHighlighted = token.lookup.lowercase() in highlightTerms
            val newStart: Int
            val newEnd: Int
            when {
                selectedStart < 0 -> {
                    newStart = index
                    newEnd = index
                }

                index in selectedStart..selectedEnd -> {
                    newStart = -1
                    newEnd = -1
                }

                index == selectedEnd + 1 || index == selectedStart - 1 -> {
                    newStart = minOf(selectedStart, index)
                    newEnd = maxOf(selectedEnd, index)
                }

                else -> {
                    newStart = index
                    newEnd = index
                }
            }
            selectedStart = newStart
            selectedEnd = newEnd
            selectedPhrase = if (newStart < 0) {
                null
            } else {
                tokens.subList(newStart, newEnd + 1)
                    .map { it.lookup }
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
            }

            // 点中 AI 高亮关键词时顺带朗读；合并相邻词或取消选择不触发，避免误读整段短语。
            if (newStart >= 0 && newStart == newEnd && clickedHighlighted) {
                onSpeak(token.lookup)
            }
        }
    }

    // 点击高光关键词标签：同步原文选区（若能在原文定位到）并直接展示预提取词条。
    val onKeywordClick: (WordDetail) -> Unit = { detail ->
        val range = findTokenRange(tokens, detail.word)
        if (range != null) {
            selectedStart = range.first
            selectedEnd = range.second
        } else {
            selectedStart = -1
            selectedEnd = -1
        }
        selectedPhrase = detail.word
        onSpeak(detail.word)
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
                .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 12.dp)
        ) {
            CardHeader(onClose = onClose)

            Spacer(modifier = Modifier.height(6.dp))
            PageIndicator(
                currentPage = pagerState.currentPage,
                onSelectPage = { target ->
                    scope.launch { pagerState.animateScrollToPage(target) }
                }
            )
            Spacer(modifier = Modifier.height(6.dp))

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) { page ->
                if (page == 0) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top
                        ) {
                            Text(
                                text = commentText,
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                lineHeight = 26.sp
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            SpeakerButton(onClick = { onSpeak(commentText) })
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        WordChips(
                            tokens = tokens,
                            highlightTerms = highlightTerms,
                            selectedStart = selectedStart,
                            selectedEnd = selectedEnd,
                            onTokenClick = onTokenClick
                        )

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )

                        // 上移：点词词义详情区占据原先顺译词义的位置，点选单词后无需下滑即可看到双层释义。
                        SectionTitle("【点词详情】")
                        Spacer(modifier = Modifier.height(8.dp))
                        WordDetailArea(
                            state = wordState,
                            commentText = commentText,
                            onRetry = { wordRetry++ },
                            onSpeak = onSpeak,
                            onSaveWord = onSaveWord
                        )

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )

                        // 高光关键词标签保持原有交互，点选关键词可直接联动上方词义详情。
                        val readySentence = sentenceState as? SentenceUiState.Ready
                        if (readySentence != null) {
                            SectionTitle("【高光关键词】")
                            Spacer(modifier = Modifier.height(8.dp))
                            KeywordChips(
                                keyWords = readySentence.result.keyWords,
                                onKeywordClick = onKeywordClick
                            )
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 16.dp),
                                color = MaterialTheme.colorScheme.outlineVariant
                            )
                        }

                        // 下沉：顺译直译与整句口语意译整体移动到第 1 页底部。
                        when (val state = sentenceState) {
                            SentenceUiState.Loading -> {
                                SectionTitle("【整句顺译】")
                                Spacer(modifier = Modifier.height(8.dp))
                                PlaceholderBlock(SENTENCE_LOADING_TEXT)
                            }

                            is SentenceUiState.Failed -> {
                                SectionTitle("【整句顺译】")
                                Spacer(modifier = Modifier.height(8.dp))
                                ErrorBlock(
                                    message = state.message,
                                    onRetry = { sentenceRetry++ }
                                )
                            }

                            is SentenceUiState.Ready -> {
                                SectionTitle("【原语序顺译直译】")
                                Spacer(modifier = Modifier.height(8.dp))
                                PlaceholderBlock(state.result.literalTranslation)

                                Spacer(modifier = Modifier.height(14.dp))
                                SectionTitle("【整句口语意译】")
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { naturalTranslationExpanded = !naturalTranslationExpanded },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                ) {
                                    Text(
                                        text = if (naturalTranslationExpanded) {
                                            "收起整句口语意译"
                                        } else {
                                            "展开整句口语意译"
                                        },
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }

                                if (naturalTranslationExpanded) {
                                    Spacer(modifier = Modifier.height(10.dp))
                                    PlaceholderBlock(
                                        text = state.result.naturalTranslation,
                                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                    )
                                } else {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = NATURAL_TRANSLATION_HINT,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "左滑进入四六级造句实战 →",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    CetPracticePanel(
                        targetWord = practiceTargetWord,
                        active = isPracticePage,
                        controller = practiceController,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

@Composable
private fun PageIndicator(
    currentPage: Int,
    onSelectPage: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        val firstSelected = currentPage == 0
        Text(
            text = "释义 · 顺译",
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onSelectPage(0) }
                .padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (firstSelected) FontWeight.Bold else FontWeight.Normal,
            color = if (firstSelected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = if (firstSelected) "● ○" else "○ ●",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.width(10.dp))
        val secondSelected = currentPage == 1
        Text(
            text = "造句实战",
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { onSelectPage(1) }
                .padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (secondSelected) FontWeight.Bold else FontWeight.Normal,
            color = if (secondSelected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

@Composable
private fun SpeakerButton(onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
        modifier = Modifier.height(34.dp)
    ) {
        Text(
            text = "🔊",
            style = MaterialTheme.typography.labelLarge
        )
    }
}

@Composable
private fun WordCardFrame(
    modifier: Modifier,
    content: @Composable () -> Unit
) {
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
                .padding(20.dp),
            content = { content() }
        )
    }
}

@Composable
private fun CardHeader(onClose: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "语境词卡",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = "屏幕实时抓取 · DeepSeek 解析",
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeywordChips(
    keyWords: List<WordDetail>,
    onKeywordClick: (WordDetail) -> Unit
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        keyWords.forEach { detail ->
            val shape = RoundedCornerShape(14.dp)
            Surface(
                modifier = Modifier
                    .clip(shape)
                    .clickable { onKeywordClick(detail) },
                shape = shape,
                color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.75f)
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                    Text(
                        text = detail.word,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    Text(
                        text = detail.contextMeaning,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        lineHeight = 16.sp
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WordChips(
    tokens: List<WordToken>,
    highlightTerms: Set<String>,
    selectedStart: Int,
    selectedEnd: Int,
    onTokenClick: (Int) -> Unit
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        tokens.forEachIndexed { index, token ->
            val isSelected = selectedStart >= 0 && index in selectedStart..selectedEnd
            val isHighlighted = token.lookup.isNotEmpty() &&
                token.lookup.lowercase() in highlightTerms
            val shape = RoundedCornerShape(50)
            val backgroundColor = when {
                isSelected -> MaterialTheme.colorScheme.primaryContainer
                isHighlighted -> MaterialTheme.colorScheme.tertiaryContainer
                else -> MaterialTheme.colorScheme.surfaceVariant
            }
            val contentColor = when {
                isSelected -> MaterialTheme.colorScheme.onPrimaryContainer
                isHighlighted -> MaterialTheme.colorScheme.onTertiaryContainer
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            val borderColor = when {
                isSelected -> MaterialTheme.colorScheme.primary
                isHighlighted -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.outlineVariant
            }

            Box(
                modifier = Modifier
                    .clip(shape)
                    .background(backgroundColor)
                    .border(
                        width = if (isSelected) 2.dp else 1.dp,
                        color = borderColor,
                        shape = shape
                    )
                    .clickable(enabled = token.lookup.isNotEmpty()) {
                        onTokenClick(index)
                    }
                    .padding(horizontal = 11.dp, vertical = 7.dp)
            ) {
                Text(
                    text = token.display,
                    style = MaterialTheme.typography.labelLarge,
                    color = contentColor,
                    fontWeight = if (isSelected || isHighlighted) {
                        FontWeight.SemiBold
                    } else {
                        FontWeight.Normal
                    }
                )
            }
        }
    }
}

@Composable
private fun WordDetailArea(
    state: WordUiState,
    commentText: String,
    onRetry: () -> Unit,
    onSpeak: (String) -> Unit,
    onSaveWord: suspend (WordDetail, String) -> Boolean
) {
    val scope = rememberCoroutineScope()
    // 选中词变化后重置记录反馈，避免用户以为新词也已经记录。
    val readyWord = (state as? WordUiState.Ready)?.detail?.word
    var saveState by remember(readyWord) { mutableStateOf<SaveState>(SaveState.Idle) }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            when (state) {
                WordUiState.Idle -> {
                    Text(
                        text = "点击任一单词查看语境含义；连续点击相邻单词可合并成短语（如 figure out）。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 20.sp
                    )
                }

                WordUiState.Loading -> {
                    Text(
                        text = WORD_LOADING_TEXT,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                is WordUiState.Failed -> {
                    Text(
                        text = state.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        lineHeight = 20.sp
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(onClick = onRetry) {
                        Text(text = "重试")
                    }
                }

                is WordUiState.Ready -> {
                    val detail = state.detail
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = detail.word,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (detail.phonetic.isNotBlank()) {
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = detail.phonetic,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        // 音标旁的小喇叭：朗读当前单词
                        SpeakerButton(onClick = { onSpeak(detail.word) })
                    }

                    // 主行：当前语境下的精准释义，C 位高亮、较大字号。
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = detail.contextMeaning,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        lineHeight = 24.sp
                    )

                    // 次行：其他常用义，紧跟主行下方的小号灰字，不额外加容器，避免撑高词卡。
                    if (detail.otherMeanings.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "其他常用义：" + detail.otherMeanings.joinToString(" / "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            lineHeight = 18.sp
                        )
                    }

                    if (detail.simpleSynonym.isNotBlank()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "英文平替",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                            ) {
                                Text(
                                    text = detail.simpleSynonym,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }

                    if (detail.usageNote.isNotBlank()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "用法点拨：${detail.usageNote}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            lineHeight = 18.sp
                        )
                    }

                    // 同义词/反义词/词根词缀提示：只有存在任一内容时才显示整块，避免留空行。
                    val hasRelationInfo = detail.synonyms.isNotEmpty() ||
                        detail.antonyms.isNotEmpty() ||
                        detail.rootHint.isNotBlank()
                    if (hasRelationInfo) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (detail.synonyms.isNotEmpty()) {
                                Text(
                                    text = "同义词：" + detail.synonyms.joinToString("、"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 18.sp
                                )
                            }
                            if (detail.antonyms.isNotEmpty()) {
                                Text(
                                    text = "反义词：" + detail.antonyms.joinToString("、"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 18.sp
                                )
                            }
                            if (detail.rootHint.isNotBlank()) {
                                Text(
                                    text = "词根词缀：${detail.rootHint}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    lineHeight = 18.sp
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = {
                            if (saveState !is SaveState.Saving && saveState !is SaveState.Saved) {
                                scope.launch {
                                    saveState = SaveState.Saving
                                    saveState = try {
                                        onSaveWord(detail, commentText)
                                        SaveState.Saved
                                    } catch (error: CancellationException) {
                                        throw error
                                    } catch (error: Exception) {
                                        SaveState.Failed
                                    }
                                }
                            }
                        },
                        modifier = Modifier.align(Alignment.End),
                        enabled = saveState !is SaveState.Saving,
                        colors = when (saveState) {
                            is SaveState.Saved -> ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                            )

                            SaveState.Failed -> ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            )

                            else -> ButtonDefaults.buttonColors()
                        }
                    ) {
                        Text(
                            text = when (saveState) {
                                SaveState.Idle -> "记录关键词"
                                SaveState.Saving -> "记录中..."
                                SaveState.Saved -> "已收录 ✓"
                                SaveState.Failed -> "记录失败，点击重试"
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ErrorBlock(
    message: String,
    onRetry: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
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

@Composable
private fun PlaceholderBlock(
    text: String,
    containerColor: androidx.compose.ui.graphics.Color =
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = containerColor
    ) {
        Text(
            text = text,
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 24.sp
        )
    }
}

@Composable
private fun SectionTitle(title: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(15.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.primary)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
    }
}

private sealed interface SentenceUiState {
    data object Loading : SentenceUiState
    data class Ready(val result: CommentAnalysisResult) : SentenceUiState
    data class Failed(val message: String) : SentenceUiState
}

private sealed interface WordUiState {
    data object Idle : WordUiState
    data object Loading : WordUiState
    data class Ready(val detail: WordDetail) : WordUiState
    data class Failed(val message: String) : WordUiState
}

private sealed interface SaveState {
    data object Idle : SaveState
    data object Saving : SaveState
    data object Saved : SaveState
    data object Failed : SaveState
}

private data class WordToken(val display: String, val lookup: String)

private fun buildWordTokens(sentence: String): List<WordToken> {
    return sentence.trim()
        .split(Regex("\\s+"))
        .filter { it.isNotBlank() }
        .map { WordToken(display = it, lookup = stripEdgePunctuation(it)) }
}

/**
 * 把 AI 返回的关键词拆成单个组成词并统一小写，用于标签 chips 的大小写不敏感高亮。
 */
private fun buildKeywordTermSet(keywords: List<String>): Set<String> {
    val terms = HashSet<String>()
    keywords.forEach { keyword ->
        keyword.trim().split(Regex("\\s+")).forEach { part ->
            val cleaned = stripEdgePunctuation(part).lowercase()
            if (cleaned.isNotEmpty()) {
                terms.add(cleaned)
            }
        }
    }
    return terms
}

private fun normalizeLookupKey(text: String): String = text.trim().lowercase()

/**
 * 在原文 token 列表中定位连续短语的下标区间（大小写与边缘标点不敏感）。
 * 找不到时返回 null，调用方仍可用关键词文本直接展示预提取词条。
 */
private fun findTokenRange(tokens: List<WordToken>, phrase: String): Pair<Int, Int>? {
    val targetWords = phrase.trim()
        .split(Regex("\\s+"))
        .map { stripEdgePunctuation(it).lowercase() }
        .filter { it.isNotEmpty() }
    if (targetWords.isEmpty() || targetWords.size > tokens.size) return null

    for (start in 0..(tokens.size - targetWords.size)) {
        val matched = targetWords.indices.all { offset ->
            tokens[start + offset].lookup.lowercase() == targetWords[offset]
        }
        if (matched) {
            return start to (start + targetWords.size - 1)
        }
    }
    return null
}

private fun stripEdgePunctuation(word: String): String {
    return word.trim { !it.isLetterOrDigit() }
}
