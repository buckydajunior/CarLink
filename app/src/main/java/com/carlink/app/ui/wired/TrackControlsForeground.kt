package com.carlink.app.ui.wired

import android.view.View
import android.view.ViewTreeObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.concurrent.atomic.AtomicBoolean

/** Main-thread lifecycle/window observations published as a worker-safe eligibility lease. */
internal class TrackControlsForeground(private val view: View, private val lifecycle: Lifecycle,
    private val changed: (Boolean) -> Unit = {}) : AutoCloseable {
    private val visible = AtomicBoolean(false)
    private var closed = false
    private var observing = false
    private var tree: ViewTreeObserver? = null
    private val lifecycleObserver = LifecycleEventObserver { _, _ -> update(view.hasWindowFocus()) }
    private val focusObserver = ViewTreeObserver.OnWindowFocusChangeListener { focused -> update(focused) }
    private val attachObserver = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) { watchWindow(); update(view.hasWindowFocus()) }
        override fun onViewDetachedFromWindow(view: View) { publish(false); unwatchWindow() }
    }

    fun observe() {
        if (closed || observing) return
        observing = true
        view.addOnAttachStateChangeListener(attachObserver)
        lifecycle.addObserver(lifecycleObserver)
        watchWindow()
        update(view.hasWindowFocus())
    }

    /** No View or Lifecycle access on the Binder worker. */
    fun isVisible(): Boolean = visible.get()

    private fun update(focused: Boolean) {
        publish(!closed && view.isAttachedToWindow && focused &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    private fun publish(value: Boolean) {
        if (visible.getAndSet(value) != value) changed(value)
    }

    private fun watchWindow() {
        unwatchWindow()
        if (!closed) view.viewTreeObserver.also { tree = it }.addOnWindowFocusChangeListener(focusObserver)
    }

    private fun unwatchWindow() {
        tree?.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusObserver)
        tree = null
    }

    override fun close() {
        closed = true
        publish(false)
        lifecycle.removeObserver(lifecycleObserver)
        view.removeOnAttachStateChangeListener(attachObserver)
        unwatchWindow()
    }
}
