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

private const val SENTENCE_LOADING_TEXT = "正在分析句式与关键词..."
private const val NATURAL_TRANSLATION_HINT = "先自己尝试理解，再展开对照整句自然翻译"

/**
 * 词卡入口：未配置 API Key 时只展示配置指引，绝不发起请求，也绝不崩溃。
 */
@Composable
fun WordCardContent(
    commentText: String,
    onClose: () -> Unit,
    onOpenMainApp: () -> Unit,
    onSpeak: (String) -> Unit,
    onSaveWord: suspend (VocabSaveRequest) -> Boolean,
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
        apiKey = apiKey,
        onClose = onClose,
        onSpeak = onSpeak,
        onSaveWord = onSaveWord,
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
    apiKey: String,
    onClose: () -> Unit,
    onSpeak: (String) -> Unit,
    onSaveWord: suspend (VocabSaveRequest) -> Boolean,
    modifier: Modifier
) {
    val tokens = remember(commentText) { buildWordTokens(commentText) }

    // 句子分析每次抓取新评论自动触发；失败后由“重试”按钮递增计数器重新发起。
    var sentenceRetry by remember { mutableStateOf(0) }
    var sentenceState by remember { mutableStateOf<SentenceUiState>(SentenceUiState.Loading) }
    LaunchedEffect(commentText, sentenceRetry) {
        sentenceState = SentenceUiState.Loading
        sentenceState = try {
            SentenceUiState.Ready(DeepSeekApiClient.analyzeSentence(commentText, apiKey))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            SentenceUiState.Failed(error.message ?: "句式分析失败，请重试")
        }
    }

    // 关键词按“单词”展开后做小写匹配，多词短语（如 figure out）的每个组成词都会高亮。
    val highlightTerms = remember(sentenceState) {
        val ready = sentenceState as? SentenceUiState.Ready
        if (ready == null) emptySet() else buildKeywordTermSet(ready.result.keywords)
    }

    // 选区用起止下标表示，支持单击选词与相邻合并成短语；-1 表示未选中。
    var selectedStart by rememberSaveable { mutableStateOf(-1) }
    var selectedEnd by rememberSaveable { mutableStateOf(-1) }
    var selectedPhrase by rememberSaveable { mutableStateOf<String?>(null) }
    var naturalTranslationExpanded by rememberSaveable { mutableStateOf(false) }

    // 词义分析跟随选区变化自动触发；缓存命中时客户端会直接返回，不产生新请求。
    var wordRetry by remember { mutableStateOf(0) }
    var wordState by remember { mutableStateOf<WordUiState>(WordUiState.Idle) }
    LaunchedEffect(selectedPhrase, wordRetry) {
        val phrase = selectedPhrase
        if (phrase == null) {
            wordState = WordUiState.Idle
            return@LaunchedEffect
        }
        wordState = WordUiState.Loading
        wordState = try {
            WordUiState.Ready(phrase, DeepSeekApiClient.analyzeWord(commentText, phrase, apiKey))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            WordUiState.Failed(phrase, error.message ?: "词义分析失败，请重试")
        }
    }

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

    WordCardFrame(modifier = modifier) {
        CardHeader(onClose = onClose)

        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = commentText,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 26.sp
        )

        Spacer(modifier = Modifier.height(8.dp))
        OutlinedButton(
            onClick = { onSpeak(commentText) },
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Text(
                text = "朗读整句",
                style = MaterialTheme.typography.labelLarge
            )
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

        when (val state = sentenceState) {
            SentenceUiState.Loading -> {
                SectionTitle("【句式与关键词】")
                Spacer(modifier = Modifier.height(8.dp))
                PlaceholderBlock(SENTENCE_LOADING_TEXT)
            }

            is SentenceUiState.Failed -> {
                SectionTitle("【句式与关键词】")
                Spacer(modifier = Modifier.height(8.dp))
                ErrorBlock(
                    message = state.message,
                    onRetry = { sentenceRetry++ }
                )
            }

            is SentenceUiState.Ready -> {
                SectionTitle("【原语序直译】")
                Spacer(modifier = Modifier.height(8.dp))
                PlaceholderBlock(state.result.literalTranslation)

                Spacer(modifier = Modifier.height(14.dp))
                SectionTitle("【整句自然翻译】")
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { naturalTranslationExpanded = !naturalTranslationExpanded },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = if (naturalTranslationExpanded) {
                            "收起整句自然翻译"
                        } else {
                            "展开整句自然翻译"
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

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant
        )

        SectionTitle("【点词详情与同义词】")
        Spacer(modifier = Modifier.height(8.dp))
        WordDetailArea(
            state = wordState,
            commentText = commentText,
            onRetry = { wordRetry++ },
            onSpeak = onSpeak,
            onSaveWord = onSaveWord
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WordDetailArea(
    state: WordUiState,
    commentText: String,
    onRetry: () -> Unit,
    onSpeak: (String) -> Unit,
    onSaveWord: suspend (VocabSaveRequest) -> Boolean
) {
    val scope = rememberCoroutineScope()
    // 选中词变化后重置收藏反馈，避免用户以为新词也已经收藏。
    val readyPhrase = (state as? WordUiState.Ready)?.phrase
    var saveState by remember(readyPhrase) { mutableStateOf<SaveState>(SaveState.Idle) }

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
                        text = "正在分析该词在当前语境下的含义...",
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "已选：${state.phrase}",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        OutlinedButton(
                            onClick = { onSpeak(state.phrase) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(text = "朗读")
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = state.result.meaning,
                        style = MaterialTheme.typography.bodyMedium,
                        lineHeight = 20.sp
                    )

                    if (state.result.simpleAlternatives.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        TagGroup(
                            title = "简单平替",
                            tags = state.result.simpleAlternatives
                        )
                    }

                    if (state.result.nativeSynonyms.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        TagGroup(
                            title = "地道同义词",
                            tags = state.result.nativeSynonyms
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    val synonyms = (state.result.simpleAlternatives + state.result.nativeSynonyms)
                        .distinct()
                        .joinToString(" / ")
                    Button(
                        onClick = {
                            if (saveState !is SaveState.Saving && saveState !is SaveState.Saved) {
                                scope.launch {
                                    saveState = SaveState.Saving
                                    saveState = try {
                                        val isNew = onSaveWord(
                                            VocabSaveRequest(
                                                word = state.phrase,
                                                meaning = state.result.meaning,
                                                synonyms = synonyms,
                                                sourceSentence = commentText
                                            )
                                        )
                                        SaveState.Saved(isNew)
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
                            text = when (val current = saveState) {
                                SaveState.Idle -> "收藏到生词本"
                                SaveState.Saving -> "收藏中..."
                                is SaveState.Saved -> if (current.isNew) {
                                    "已收藏"
                                } else {
                                    "已在生词本中"
                                }

                                SaveState.Failed -> "收藏失败，点击重试"
                            }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TagGroup(title: String, tags: List<String>) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(modifier = Modifier.height(6.dp))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        tags.forEach { tag ->
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
            ) {
                Text(
                    text = tag,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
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
    data class Ready(val result: SentenceAnalysisResult) : SentenceUiState
    data class Failed(val message: String) : SentenceUiState
}

private sealed interface WordUiState {
    data object Idle : WordUiState
    data object Loading : WordUiState
    data class Ready(val phrase: String, val result: WordAnalysisResult) : WordUiState
    data class Failed(val phrase: String, val message: String) : WordUiState
}

private sealed interface SaveState {
    data object Idle : SaveState
    data object Saving : SaveState
    data class Saved(val isNew: Boolean) : SaveState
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

private fun stripEdgePunctuation(word: String): String {
    return word.trim { !it.isLetterOrDigit() }
}
