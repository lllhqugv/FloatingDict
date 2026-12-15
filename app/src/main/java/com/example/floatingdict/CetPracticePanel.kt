package com.example.floatingdict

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 单个目标词的造句实战会话状态：题目缓存、草稿、批改结果与提示展开状态。
 * 状态挂在词卡会话级的 CetPracticeController 上，翻回第 1 页再滑回来时仍然保留。
 */
class CetWordSession(val key: String) {
    var challenge: CetSentenceChallenge? by mutableStateOf(null)
    var isLoading: Boolean by mutableStateOf(false)
    var errorMessage: String? by mutableStateOf(null)

    // 每次点击“换一题”递增；loadedToken 记录最近一次已处理完成的轮次。
    var refreshToken: Int by mutableIntStateOf(0)
    var loadedToken: Int = -1

    var userEnglish: String by mutableStateOf("")
    var evaluation: CetEvaluation? by mutableStateOf(null)
    var evaluationLoading: Boolean by mutableStateOf(false)
    var evaluationError: String? by mutableStateOf(null)

    var vocabExpanded: Boolean by mutableStateOf(false)
    var structureExpanded: Boolean by mutableStateOf(false)
}

/**
 * 悬浮词卡第 2 页的状态控制器。
 *
 * 缓存按归一化目标词（trim + lowercase）为维度保存，并单独记录正在请求中的单词集合，
 * 避免翻页来回触发重复请求或同一单词并发重复请求。仅存在于当前词卡会话，
 * 词卡关闭时由宿主调用 clear() 释放协程并清空缓存。
 */
class CetPracticeController {

    // 协程作用域独立于第 2 页组合：滑回第 1 页不会取消正在进行的出题/批改请求。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Any()
    private val sessions = LinkedHashMap<String, CetWordSession>()
    private val inFlightWords = HashSet<String>()

    fun sessionFor(word: String): CetWordSession? {
        val key = normalizeWordKey(word)
        if (key.isEmpty()) return null
        synchronized(lock) {
            return sessions.getOrPut(key) { CetWordSession(key) }
        }
    }

    /**
     * 按需触发/复用出题请求。
     * - 非强制且当前轮次已有缓存或已失败结论：直接复用，不发请求；
     * - 同一单词已有请求在途：不并发重复请求，由在途请求完成后按轮次补发；
     * - forceRefresh=true（换一题/重试）：递增轮次，绕过缓存重新请求并覆盖缓存条目。
     */
    fun ensureChallenge(word: String, forceRefresh: Boolean = false) {
        val key = normalizeWordKey(word)
        if (key.isEmpty()) return
        val session = sessionFor(word) ?: return

        if (forceRefresh) {
            session.refreshToken++
            session.errorMessage = null
        }
        val token = session.refreshToken

        // 情况 A/B：同一轮次已有成功题目或失败提示，直接读缓存，不进入加载态也不发网络请求。
        if (session.loadedToken == token &&
            (session.challenge != null || session.errorMessage != null)
        ) {
            return
        }
        // 情况 C 或首次加载：同一单词已有请求在途时不并发重复请求。
        if (!tryBeginLoad(key)) return

        session.isLoading = true
        scope.launch {
            try {
                val challenge = DeepSeekApiClient.generateCetSentenceChallenge(key)
                synchronized(lock) {
                    // 请求期间用户又点了换一题：旧轮次结果直接丢弃，不覆盖缓存。
                    if (session.refreshToken == token) {
                        session.challenge = challenge
                        session.loadedToken = token
                        session.errorMessage = null
                        resetDraft(session)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                synchronized(lock) {
                    if (session.refreshToken == token) {
                        // 保留原有题目缓存（若有），只记录错误提示；loadedToken 对齐当前轮次，等用户手动重试。
                        session.errorMessage = error.message ?: "出题失败，请重试"
                        session.loadedToken = token
                    }
                }
            } finally {
                session.isLoading = false
                endLoad(key)
                // 在途期间用户又点了换一题导致本轮结果过期时，为最新轮次补发一次请求。
                val needReplace = synchronized(lock) {
                    scope.isActive &&
                        session.refreshToken != session.loadedToken &&
                        session.errorMessage == null
                }
                if (needReplace) {
                    ensureChallenge(key)
                }
            }
        }
    }

    /**
     * 提交批改：草稿保存在 session 中，翻页回来后仍可重试或查看上次批改结果。
     */
    fun submitEvaluation(word: String) {
        val key = normalizeWordKey(word)
        val session = sessionFor(word) ?: return
        val challenge = session.challenge ?: return
        val answer = session.userEnglish.trim()
        if (answer.isEmpty() || session.evaluationLoading) return

        session.evaluationLoading = true
        session.evaluationError = null
        scope.launch {
            try {
                val result = DeepSeekApiClient.evaluateCetTranslation(
                    targetWord = challenge.targetWord.ifBlank { key },
                    chineseSentence = challenge.chineseSentence,
                    userEnglish = answer
                )
                synchronized(lock) {
                    // 换题后旧的批改结果不能回填到新题目上。
                    if (session.challenge === challenge) {
                        session.evaluation = result
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                synchronized(lock) {
                    if (session.challenge === challenge) {
                        session.evaluationError = error.message ?: "批改失败，请重试"
                    }
                }
            } finally {
                session.evaluationLoading = false
            }
        }
    }

    /**
     * 词卡关闭/销毁时调用：取消在途请求并清空本次抓词的临时会话缓存。
     */
    fun clear() {
        scope.cancel()
        synchronized(lock) {
            sessions.clear()
            inFlightWords.clear()
        }
    }

    private fun tryBeginLoad(key: String): Boolean = synchronized(lock) {
        inFlightWords.add(key)
    }

    private fun endLoad(key: String) {
        synchronized(lock) {
            inFlightWords.remove(key)
        }
    }

    private fun resetDraft(session: CetWordSession) {
        session.userEnglish = ""
        session.evaluation = null
        session.evaluationError = null
        session.vocabExpanded = false
        session.structureExpanded = false
    }
}

private fun normalizeWordKey(word: String): String = word.trim().lowercase()

/**
 * 四六级单目标词造句实战面板：悬浮词卡第 2 页与主界面 Tab 2 共用。
 *
 * 懒加载约束：只有 active=true（用户已翻到词卡第 2 页 / 已进入实战 Tab）且存在目标词时
 * 才通过控制器按需出题；停留在第 1 页时绝不请求。
 */
@Composable
fun CetPracticePanel(
    targetWord: String?,
    active: Boolean,
    onPickAnotherWord: (() -> Boolean)? = null,
    modifier: Modifier = Modifier,
    missingWordHint: String = "先在第 1 页点选一个单词，再滑到这里开始造句",
    controller: CetPracticeController? = null
) {
    // 外部传入控制器时由宿主负责 clear()（悬浮词卡会话级缓存）；
    // 未传入时（主界面 Tab 2）使用组合内自建控制器并在离开组合时清理。
    val internalController = remember { CetPracticeController() }
    val practiceController = controller ?: internalController
    DisposableEffect(Unit) {
        onDispose {
            if (controller == null) {
                internalController.clear()
            }
        }
    }

    val displayWord = targetWord?.trim().orEmpty()
    val session = remember(displayWord) { practiceController.sessionFor(displayWord) }

    // 翻入第 2 页 / 切换到新单词时只触发一次“按需确保”：已缓存则直接命中，不显示加载态。
    LaunchedEffect(active, displayWord) {
        if (active && displayWord.isNotEmpty() && session != null) {
            practiceController.ensureChallenge(displayWord, forceRefresh = false)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 16.dp)
    ) {
        if (session == null) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = missingWordHint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 22.sp
            )
            return@Column
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "目标词：$displayWord",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            OutlinedButton(
                onClick = {
                    // 主界面 Tab 2 先尝试随机换一个词；没有别的词可换时（或悬浮词卡第 2 页）
                    // 走 forceRefresh，绕过缓存重新生成当前词的新题目。
                    val pickedNewWord = onPickAnotherWord?.invoke() ?: false
                    if (!pickedNewWord) {
                        practiceController.ensureChallenge(displayWord, forceRefresh = true)
                    }
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(text = "换一题")
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        val challenge = session.challenge
        val errorMessage = session.errorMessage

        if (challenge == null) {
            when {
                session.isLoading -> {
                    Text(
                        text = "正在生成四六级造句题...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                errorMessage != null -> {
                    CetPanelErrorBlock(
                        message = errorMessage,
                        onRetry = {
                            practiceController.ensureChallenge(displayWord, forceRefresh = true)
                        }
                    )
                }

                else -> {
                    Text(
                        text = "等待出题...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            // 换一题进行中：保留旧题目展示，仅给出轻量提示，不整页转圈。
            if (session.isLoading) {
                Text(
                    text = "正在生成新题目...",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(6.dp))
            }
            if (errorMessage != null) {
                CetPanelErrorBlock(
                    message = errorMessage,
                    onRetry = {
                        practiceController.ensureChallenge(displayWord, forceRefresh = true)
                    }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "中文题目 · 用英文翻译并正确使用 $displayWord",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = challenge.chineseSentence,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 24.sp
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { session.vocabExpanded = !session.vocabExpanded },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(text = if (session.vocabExpanded) "收起核心词汇包" else "核心词汇包")
                }
                OutlinedButton(
                    onClick = { session.structureExpanded = !session.structureExpanded },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(text = if (session.structureExpanded) "收起英文语序骨架" else "英文语序骨架")
                }
            }

            if (session.vocabExpanded) {
                Spacer(modifier = Modifier.height(8.dp))
                CetHintBlock(title = "核心词汇包") {
                    if (challenge.vocabHint.isEmpty()) {
                        Text(
                            text = "本题暂无额外词汇提示",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        challenge.vocabHint.forEach { item ->
                            Text(
                                text = "· $item",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                lineHeight = 20.sp
                            )
                        }
                    }
                }
            }

            if (session.structureExpanded) {
                Spacer(modifier = Modifier.height(8.dp))
                CetHintBlock(title = "英文语序骨架") {
                    Text(
                        text = challenge.structureHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = 20.sp
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = session.userEnglish,
                onValueChange = { session.userEnglish = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 96.dp),
                label = { Text(text = "用英文翻译这句话，并用上 $displayWord") },
                minLines = 3,
                enabled = !session.evaluationLoading
            )

            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = { practiceController.submitEvaluation(displayWord) },
                modifier = Modifier.fillMaxWidth(),
                enabled = session.userEnglish.isNotBlank() && !session.evaluationLoading
            ) {
                Text(
                    text = if (session.evaluationLoading) {
                        "批改中..."
                    } else {
                        "提交 AI 批改"
                    }
                )
            }

            val evaluationError = session.evaluationError
            when {
                session.evaluationLoading -> {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "AI 正在批改你的翻译...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                evaluationError != null -> {
                    Spacer(modifier = Modifier.height(10.dp))
                    CetPanelErrorBlock(
                        message = evaluationError,
                        onRetry = { practiceController.submitEvaluation(displayWord) }
                    )
                }

                session.evaluation != null -> {
                    Spacer(modifier = Modifier.height(12.dp))
                    CetEvaluationCard(evaluation = session.evaluation!!)
                }
            }
        }
    }
}

@Composable
private fun CetEvaluationCard(evaluation: CetEvaluation) {
    // 第 2 页悬浮窗高度有限，教练点评默认展开但支持一键收起，长文由页面滚动容器承接。
    var feedbackExpanded by remember(evaluation) { mutableStateOf(true) }
    val hasDetailedFeedback = evaluation.feedbackHighlight.isNotBlank() ||
        evaluation.feedbackImprovement.isNotBlank() ||
        evaluation.feedbackNextTip.isNotBlank()

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CetHintBlock(
            title = "目标词用法检查",
            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
        ) {
            Text(
                text = evaluation.targetWordCheck,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                lineHeight = 22.sp
            )
        }

        if (hasDetailedFeedback) {
            CetHintBlock(title = "教练详细点评") {
                OutlinedButton(
                    onClick = { feedbackExpanded = !feedbackExpanded },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = if (feedbackExpanded) "收起点评" else "展开点评",
                        style = MaterialTheme.typography.labelMedium
                    )
                }
                if (feedbackExpanded) {
                    CoachFeedbackPoint(label = "1. 亮点肯定", content = evaluation.feedbackHighlight)
                    CoachFeedbackPoint(label = "2. 改进解析", content = evaluation.feedbackImprovement)
                    CoachFeedbackPoint(label = "3. 下次小建议", content = evaluation.feedbackNextTip)
                }
            }
        }

        CetHintBlock(title = "保底微调版") {
            Text(
                text = evaluation.minimalFix,
                style = MaterialTheme.typography.bodyMedium,
                lineHeight = 22.sp
            )
        }
        CetHintBlock(
            title = "四六级高分参考译文",
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        ) {
            Text(
                text = evaluation.cetReference,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 22.sp
            )
        }
    }
}

@Composable
private fun CoachFeedbackPoint(label: String, content: String) {
    if (content.isBlank()) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = content,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 20.sp
        )
    }
}

@Composable
private fun CetHintBlock(
    title: String,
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
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            content()
        }
    }
}

@Composable
private fun CetPanelErrorBlock(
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
