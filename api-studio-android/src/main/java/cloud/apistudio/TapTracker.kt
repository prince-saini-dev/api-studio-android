package cloud.apistudio

import android.annotation.TargetApi
import android.os.Build
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.TextView
import kotlin.math.abs

/** Sees every touch of an activity window, notes taps on clickable views, and passes everything on unchanged. */
internal class TapTracker private constructor(
    private val window: Window,
    private val original: Window.Callback,
) : Window.Callback by original {
    private var downX = 0f
    private var downY = 0f

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        try {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                }
                MotionEvent.ACTION_UP -> noteTap(event)
            }
        } catch (_: Throwable) {
            // Never get in the way of a touch.
        }
        return original.dispatchTouchEvent(event)
    }

    private fun noteTap(event: MotionEvent) {
        val trail = ApiStudio.client?.trail ?: return
        if (!trail.options.trackTaps) return
        val root = window.decorView
        val slop = ViewConfiguration.get(root.context).scaledTouchSlop
        if (abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop) return // a scroll or swipe
        val view = findClickable(root, event.rawX.toInt(), event.rawY.toInt()) ?: return
        ApiStudio.trackTap(describe(view, trail.options.recordTapText))
    }

    // `by original` leaves out Java default methods, so these are passed on by hand.
    @TargetApi(Build.VERSION_CODES.N)
    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>?, menu: Menu?, deviceId: Int) {
        original.onProvideKeyboardShortcuts(data, menu, deviceId)
    }

    @TargetApi(Build.VERSION_CODES.O)
    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        original.onPointerCaptureChanged(hasCapture)
    }

    companion object {
        fun install(window: Window) {
            val current = window.callback ?: return
            if (current !is TapTracker) window.callback = TapTracker(window, current)
        }

        /** The innermost visible, clickable view at a screen position. */
        internal fun findClickable(view: View, x: Int, y: Int): View? {
            if (view.visibility != View.VISIBLE) return null
            val at = IntArray(2).also(view::getLocationOnScreen)
            if (x < at[0] || y < at[1] || x >= at[0] + view.width || y >= at[1] + view.height) return null
            if (view is ViewGroup) {
                for (i in view.childCount - 1 downTo 0) findClickable(view.getChildAt(i), x, y)?.let { return it }
            }
            return view.takeIf { it.isEnabled && (it.isClickable || it is EditText) }
        }

        /** Type, label and view id. What the user typed is never read. */
        internal fun describe(view: View, useText: Boolean): String {
            val text = if (useText) view.contentDescription?.toString()?.takeIf { it.isNotBlank() } ?: textOf(view) else null
            // One character is most likely a key of the app's own PIN pad.
            val label = text?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.length > 1 }
            val id = try {
                if (view.id == View.NO_ID) null else view.resources.getResourceEntryName(view.id)
            } catch (_: Exception) {
                null // generated id
            }
            return buildString {
                append(view.javaClass.simpleName.removePrefix("AppCompat").removePrefix("Material").ifEmpty { "view" })
                if (label != null) append(" \"").append(label.cut(80)).append('"')
                if (id != null) append(" #").append(id)
            }
        }

        private fun textOf(view: View): String? = when (view) {
            is EditText -> view.hint?.toString()?.takeIf { it.isNotBlank() }
            is TextView -> view.text?.toString()?.takeIf { it.isNotBlank() }
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { i ->
                view.getChildAt(i).takeIf { it.visibility == View.VISIBLE && it !is EditText }?.let(::textOf)
            }
            else -> null
        }
    }
}
