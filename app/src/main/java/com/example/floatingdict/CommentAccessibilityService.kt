package com.example.floatingdict

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.Locale
import kotlin.math.hypot

/**
 * 无障碍抓词服务。
 *
 * 负责读取目标应用窗口中的文本节点：按屏幕坐标找出用户松手位置的评论文本；
 * 以及按用户轻点悬浮球读取当前聚焦输入框文本，或在用户确认后把修正版写回该输入框。
 */
class CommentAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "onServiceConnected: 无障碍服务已连接")
    }

    // 事件回调保持空实现：节点遍历只在用户松手取词时触发，避免高频事件造成无谓耗电。
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        // 系统解绑（用户关闭开关、系统清理或重新绑定）时记录日志，便于区分“被系统杀”与“App 崩溃”。
        Log.w(TAG, "onUnbind: 无障碍服务被系统解绑（可能被系统清理或用户关闭开关）")
        // 系统关闭无障碍服务后立即断开静态引用，避免持有已销毁的 Service。
        if (instance === this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy: 无障碍服务销毁")
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun findCommentAtCoordinateInternal(rawX: Float, rawY: Float): String? {
        val rootNode = resolveTargetRootNode() ?: return null
        return try {
            val candidates = mutableListOf<TextNodeCandidate>()
            // IntArray 充当递归计数器，限制极端页面上的遍历总量，避免取词阻塞过久。
            collectCandidates(rootNode, candidates, IntArray(1))
            matchCandidate(rawX, rawY, candidates)
        } finally {
            recycleNode(rootNode)
        }
    }

    private fun resolveTargetRootNode(): AccessibilityNodeInfo? {
        // 只看 TYPE_APPLICATION，避免把本应用 TYPE_APPLICATION_OVERLAY 的悬浮球/词卡文字抓进来。
        val windowList = windows.orEmpty()
        return try {
            val applicationWindows = windowList
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val targetWindow = applicationWindows.firstOrNull { it.isActive }
                ?: applicationWindows.firstOrNull()
            targetWindow?.root ?: rootInActiveWindow
        } finally {
            // 窗口包装对象同样来自系统跨进程查询，用完回收（Android 13+ 为空操作）。
            windowList.forEach { recycleWindow(it) }
        }
    }

    private fun collectCandidates(
        node: AccessibilityNodeInfo,
        output: MutableList<TextNodeCandidate>,
        traversed: IntArray
    ) {
        if (traversed[0] >= MAX_TRAVERSED_NODES) return
        traversed[0]++

        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() && isCandidateText(text) && node.isVisibleToUser) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (bounds.width() > 0 && bounds.height() > 0) {
                output += TextNodeCandidate(text = text, bounds = bounds)
            }
        }

        // AccessibilityNodeInfo 是系统跨进程对象的包装，取出的子节点用完应回收（API 33+ 回收为空操作）。
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try {
                collectCandidates(child, output, traversed)
            } finally {
                recycleNode(child)
            }
        }
    }

    private fun isCandidateText(text: String): Boolean {
        if (text.length < MIN_TEXT_LENGTH) return false
        if (text.lowercase(Locale.ROOT) in IGNORED_UI_TEXTS) return false
        if (COUNT_REGEX.matches(text) || TIME_AGO_REGEX.matches(text)) return false
        // 只保留至少含一个英文字母的节点，数字、标点和表情会被同时过滤掉。
        return ENGLISH_LETTER_REGEX.containsMatchIn(text)
    }

    private fun matchCandidate(
        rawX: Float,
        rawY: Float,
        candidates: List<TextNodeCandidate>
    ): String? {
        val screenX = rawX.toInt()
        val screenY = rawY.toInt()

        // 第一级：直接命中。父子容器可能带同样文字，取面积最小者通常就是真正的文本节点。
        val directHit = candidates
            .asSequence()
            .filter { it.bounds.contains(screenX, screenY) }
            .minByOrNull { it.bounds.width().toLong() * it.bounds.height().toLong() }
        if (directHit != null) {
            return directHit.text
        }

        // 第二级：松手点在文字上下空白处时，允许较小范围吸附到最近的评论节点。
        var nearest: TextNodeCandidate? = null
        var nearestDistance = Float.MAX_VALUE
        candidates.forEach { candidate ->
            val distance = distanceToNeighbor(candidate.bounds, rawX, rawY) ?: return@forEach
            if (distance < nearestDistance) {
                nearestDistance = distance
                nearest = candidate
            }
        }
        return nearest?.text
    }

    private fun distanceToNeighbor(bounds: Rect, rawX: Float, rawY: Float): Float? {
        if (rawX < bounds.left - HORIZONTAL_TOLERANCE_PX ||
            rawX > bounds.right + HORIZONTAL_TOLERANCE_PX
        ) {
            return null
        }

        val distanceX = when {
            rawX < bounds.left -> bounds.left - rawX
            rawX > bounds.right -> rawX - bounds.right
            else -> 0f
        }
        val distanceY = when {
            rawY < bounds.top -> bounds.top - rawY
            rawY > bounds.bottom -> rawY - bounds.bottom
            else -> 0f
        }
        if (distanceY > VERTICAL_TOLERANCE_PX) return null
        return hypot(distanceX, distanceY)
    }

    private fun getFocusedInputTextInternal(): String? {
        return withFocusedEditableNode { node -> node.text?.toString() }
    }

    private fun setFocusedInputTextInternal(text: String): Boolean {
        return withFocusedEditableNode { node ->
            val setTextArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val textApplied = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArgs)
            if (textApplied) {
                // 写回后把光标移到句尾，方便用户继续输入或直接发送；个别 App 不支持选区操作，忽略其结果。
                val selectionArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, text.length)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, text.length)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionArgs)
            }
            textApplied
        } ?: false
    }

    /**
     * 找到当前聚焦的可编辑输入框并对其执行操作。
     * 优先用系统 FOCUS_INPUT 直接命中；部分 App 不暴露该焦点，再在应用窗口内限深遍历兜底。
     * 节点是系统跨进程包装对象，取出后必须回收（API 33+ 回收为空操作）。
     */
    private fun <T> withFocusedEditableNode(block: (AccessibilityNodeInfo) -> T): T? {
        val rootNode = resolveTargetRootNode() ?: return null
        return try {
            val focusedNode = try {
                rootNode.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            } catch (error: Exception) {
                null
            }
            if (focusedNode != null) {
                try {
                    if (focusedNode.isEditable) {
                        return block(focusedNode)
                    }
                } finally {
                    recycleNode(focusedNode)
                }
            }
            findFocusedEditableInTree(rootNode, IntArray(1), block)
        } finally {
            recycleNode(rootNode)
        }
    }

    // 遍历上限复用 MAX_TRAVERSED_NODES，避免极端页面拖慢悬浮球轻点响应。
    private fun <T> findFocusedEditableInTree(
        node: AccessibilityNodeInfo,
        traversed: IntArray,
        block: (AccessibilityNodeInfo) -> T
    ): T? {
        if (traversed[0] >= MAX_TRAVERSED_NODES) return null
        traversed[0]++
        if (node.isEditable && node.isFocused) {
            return block(node)
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val result = try {
                findFocusedEditableInTree(child, traversed, block)
            } finally {
                recycleNode(child)
            }
            if (result != null) return result
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo?) {
        node?.recycle()
    }

    @Suppress("DEPRECATION")
    private fun recycleWindow(window: AccessibilityWindowInfo?) {
        window?.recycle()
    }

    companion object {
        private const val TAG = "CommentAccessibilityService"
        private const val MIN_TEXT_LENGTH = 3
        private const val MAX_TRAVERSED_NODES = 1500
        private const val HORIZONTAL_TOLERANCE_PX = 80f
        private const val VERTICAL_TOLERANCE_PX = 180f

        private val COUNT_REGEX = Regex("""^\d+(\.\d+)?[KMBkmb]?$""")
        private val TIME_AGO_REGEX = Regex("""^\d+[smhdw]$""")
        private val ENGLISH_LETTER_REGEX = Regex("[A-Za-z]")

        private val IGNORED_UI_TEXTS = setOf(
            "reply",
            "view replies",
            "view more replies",
            "add comment...",
            "like",
            "share",
            "follow",
            "following",
            "sponsored",
            "creator",
            "liked by creator"
        )

        // 由 onServiceConnected/onUnbind/onDestroy 成对维护，避免静态引用泄漏。
        @Volatile
        private var instance: CommentAccessibilityService? = null

        /**
         * 读取系统无障碍开关：检查 ENABLED_ACCESSIBILITY_SERVICES 中是否包含本服务。
         * 不依赖静态 instance，避免“开关已开但服务暂未连上”被误判为未开启而引导用户重开。
         */
        @JvmStatic
        fun isServiceEnabled(context: Context): Boolean {
            val enabledServices = try {
                Settings.Secure.getString(
                    context.applicationContext.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            } catch (error: Exception) {
                Log.e(TAG, "读取无障碍开关失败", error)
                null
            } ?: return false

            val expected = ComponentName(context.applicationContext, CommentAccessibilityService::class.java)
            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                val component = ComponentName.unflattenFromString(splitter.next())
                if (component != null && component == expected) {
                    return true
                }
            }
            return false
        }

        @JvmStatic
        fun isConnected(): Boolean = instance != null

        /**
         * 三态：开关未开 / 开关已开但服务尚未连接 / 已连接。
         * 开关开启到 onServiceConnected 之间通常有短暂延迟，期间应提示“正在连接”而不是引导重开。
         */
        @JvmStatic
        fun getServiceState(context: Context): AccessibilityServiceState {
            if (!isServiceEnabled(context)) {
                return AccessibilityServiceState.DISABLED
            }
            return if (isConnected()) {
                AccessibilityServiceState.CONNECTED
            } else {
                AccessibilityServiceState.CONNECTING
            }
        }

        @JvmStatic
        fun findCommentAtCoordinate(rawX: Float, rawY: Float): String? {
            return instance?.findCommentAtCoordinateInternal(rawX, rawY)
        }

        @JvmStatic
        fun getFocusedInputText(): String? {
            return instance?.getFocusedInputTextInternal()
        }

        // 返回是否成功写入文本；返回 false 时由界面降级为“复制修正版”。
        @JvmStatic
        fun setFocusedInputText(text: String): Boolean {
            return instance?.setFocusedInputTextInternal(text) ?: false
        }
    }
}

internal data class TextNodeCandidate(
    val text: String,
    val bounds: Rect
)

// 无障碍服务三态：系统开关未开 → 开关已开但尚未连接 → 已连接可正常取词/纠错。
enum class AccessibilityServiceState {
    DISABLED,
    CONNECTING,
    CONNECTED
}
