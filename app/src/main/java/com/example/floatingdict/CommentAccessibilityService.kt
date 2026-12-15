package com.example.floatingdict

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.Locale
import kotlin.math.hypot

/**
 * 无障碍抓词服务。
 *
 * 只负责读取目标应用窗口中的文本节点，并按屏幕坐标找出用户松手位置的评论文本。
 * 不处理点击、不修改其他应用内容。
 */
class CommentAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    // 事件回调保持空实现：节点遍历只在用户松手取词时触发，避免高频事件造成无谓耗电。
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        // 系统关闭无障碍服务后立即断开静态引用，避免持有已销毁的 Service。
        if (instance === this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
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

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo?) {
        node?.recycle()
    }

    @Suppress("DEPRECATION")
    private fun recycleWindow(window: AccessibilityWindowInfo?) {
        window?.recycle()
    }

    companion object {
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

        @JvmStatic
        fun isServiceEnabled(): Boolean = instance != null

        @JvmStatic
        fun findCommentAtCoordinate(rawX: Float, rawY: Float): String? {
            return instance?.findCommentAtCoordinateInternal(rawX, rawY)
        }
    }
}

internal data class TextNodeCandidate(
    val text: String,
    val bounds: Rect
)
