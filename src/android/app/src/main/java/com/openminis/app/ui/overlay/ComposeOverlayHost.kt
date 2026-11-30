package com.openminis.app.ui.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner

/**
 * Hosts a Compose surface inside a `WindowManager` overlay.
 *
 * ## Why this class exists
 *
 * A `ComposeView` is not just a view: it reads its `LifecycleOwner` and
 * `SavedStateRegistryOwner` from the *view tree*, and an activity-less window
 * has neither. Drop a `ComposeView` into a `WindowManager` overlay without
 * supplying them and the first composition throws.
 *
 * [OverlayCompositionOwners] supplies both, and the host wires them into the
 * view tree before the content is set.
 *
 * ## Focus
 *
 * [focusable] controls whether the window can take keyboard focus. A surface
 * that only reports status does not need it; a surface with a text field does,
 * and without it the IME never attaches and the field cannot be typed into.
 */
class ComposeOverlayHost(
    private val context: Context,
    private val tag: String,
) {

    private var windowManager: WindowManager? = null
    private var root: View? = null
    private var composeView: ComposeView? = null
    private var owners: OverlayCompositionOwners? = null
    private var params: WindowManager.LayoutParams? = null

    val isAttached: Boolean get() = root != null

    /** Current on-screen size, for keeping the bar reachable when dragged. */
    val widthPx: Int get() = root?.width ?: 0
    val heightPx: Int get() = root?.height ?: 0

    /**
     * Attach the overlay. [params] describes the window; [focusable] decides
     * whether it may take keyboard focus.
     *
     * Must be called on the main thread: the lifecycle owner this creates
     * registers itself with `LifecycleRegistry.addObserver`, which the
     * framework only allows there.
     */
    fun attach(
        params: WindowManager.LayoutParams,
        focusable: Boolean,
        content: @Composable () -> Unit,
    ): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Log.w(TAG, "overlay '$tag' attach called off the main thread")
            return false
        }
        if (root != null) return true
        return try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: return false
            windowManager = wm

            val layoutParams = params.apply {
                flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                if (!focusable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                else flags = flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            }
            this.params = layoutParams

            val owners = OverlayCompositionOwners()
            this.owners = owners

            val compose = ComposeView(context).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                setViewTreeLifecycleOwner(owners)
                setViewTreeSavedStateRegistryOwner(owners)
                setContent(content)
            }
            composeView = compose

            val container = android.widget.FrameLayout(context).apply {
                // The owners have to sit on the WINDOW ROOT, not only on the
                // ComposeView inside it. Compose resolves the window
                // recomposer from the root of the window it is attached to
                // (createLifecycleAwareWindowRecomposer walks UP from there),
                // so tagging only the ComposeView leaves the root without an
                // owner and the first frame throws
                // "ViewTreeLifecycleOwner not found".
                setViewTreeLifecycleOwner(owners)
                setViewTreeSavedStateRegistryOwner(owners)
                addView(compose)
            }
            root = container

            wm.addView(container, layoutParams)
            Log.i(TAG, "overlay '$tag' attached (focusable=$focusable)")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "overlay '$tag' attach failed: ${t.message}")
            detach()
            false
        }
    }

    /** Re-apply window parameters (position, flags, soft input). */
    fun updateLayout(transform: (WindowManager.LayoutParams) -> Unit) {
        val wm = windowManager ?: return
        val view = root ?: return
        val p = params ?: return
        try {
            transform(p)
            wm.updateViewLayout(view, p)
        } catch (_: Throwable) {
        }
    }

    /** Move the overlay to the front of its window. */
    fun bringToFront() {
        val wm = windowManager ?: return
        val view = root ?: return
        try {
            wm.updateViewLayout(view, params ?: return)
        } catch (_: Throwable) {
        }
    }

    fun detach() {
        val wm = windowManager
        val view = root
        if (wm != null && view != null) {
            try {
                wm.removeView(view)
            } catch (_: Throwable) {
            }
        }
        try {
            owners?.destroy()
        } catch (_: Throwable) {
        }
        owners = null
        composeView = null
        root = null
        params = null
    }

    /**
     * Fade the surface out without detaching it.
     *
     * Used by the screenshot shutter: the overlay has to disappear for the
     * capture and come straight back, so hiding the view would drop the
     * window and lose the user's input.
     */
    fun setAlpha(alpha: Float) {
        composeView?.alpha = alpha
    }

    fun setVisible(visible: Boolean) {
        composeView?.visibility = if (visible) android.view.View.VISIBLE else android.view.View.INVISIBLE
    }

    /** Ask the IME to attach to the focused field. */
    fun showKeyboard() {        val view = composeView ?: return
        view.post {
            try {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Throwable) {
            }
        }
    }

    fun hideKeyboard() {
        val view = composeView ?: return
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "ComposeOverlayHost"

        /** Overlay type for API 26+; the pre-O fallback is the legacy phone type. */
        fun overlayType(): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

        /** A translucent, wrap-content window. */
        fun defaultParams(gravity: Int = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL): WindowManager.LayoutParams =
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply { this.gravity = gravity }
    }
}

/**
 * The owners a `ComposeView` outside an activity needs.
 *
 * A `LifecycleRegistry` driven by attach/detach, and a
 * `SavedStateRegistryController` restored once. Both are the minimum Compose
 * requires to compose; without them the first frame throws.
 */
class OverlayCompositionOwners : LifecycleOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    init {
        // addObserver — and therefore performRestore — is main-thread only.
        // The host already guarantees it attaches there; this is the second
        // line of defence for a caller that reaches the owner directly.
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "OverlayCompositionOwners must be created on the main thread"
        }
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    fun destroy() {
        if (lifecycleRegistry.currentState != Lifecycle.State.DESTROYED) {
            lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        }
    }
}
