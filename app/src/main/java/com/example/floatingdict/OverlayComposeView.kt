package com.example.floatingdict

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.AbstractComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/**
 * 供 WindowManager 悬浮窗使用的 Compose 宿主。
 *
 * 普通 ComposeView 依赖 Activity 提供的 ViewTreeLifecycleOwner / SavedStateRegistryOwner；
 * 本视图通过 WindowManager 直接添加到服务窗口，没有 Activity 宿主，因此必须自行实现并注册，
 * 否则 rememberSaveable 或 Compose 的窗口重组会抛出 “ViewTreeLifecycleOwner not found”。
 */
class OverlayComposeView(
    context: Context,
    private val content: @Composable () -> Unit
) : AbstractComposeView(context), LifecycleOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    init {
        // 在视图 attach 前把 Owner 挂到 View 树上，Compose 首次查找时才能拿到有效实例。
        setViewTreeLifecycleOwner(this)
        setViewTreeSavedStateRegistryOwner(this)

        // SavedStateRegistry 1.5+ 要求 performRestore 发生在生命周期仍为 INITIALIZED 时。
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
    }

    @Composable
    override fun Content() {
        content()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Compose 窗口重组需要至少 STARTED；悬浮窗显示期间保持 RESUMED。
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        // 视图被 WindowManager 移除后立即结束生命周期，避免 Recomposer 与协程悬挂。
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
    }
}
