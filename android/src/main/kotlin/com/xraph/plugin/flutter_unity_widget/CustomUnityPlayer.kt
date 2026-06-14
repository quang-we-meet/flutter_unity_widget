package com.xraph.plugin.flutter_unity_widget

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.Configuration
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import com.unity3d.player.IUnityPlayerLifecycleEvents
import com.unity3d.player.UnityPlayerForActivityOrService
import kotlin.math.hypot

/**
 * Unity 6 (6000.x) made com.unity3d.player.UnityPlayer an abstract NON-View class; the view is
 * UnityPlayerForActivityOrService.getView(). This wrapper is a real View (FrameLayout) hosting the
 * Unity view, so the rest of the plugin keeps treating CustomUnityPlayer as a View, while player
 * lifecycle calls are delegated. Touch deviceId fix kept (Flutter virtual display sends deviceId 0,
 * which Unity's new Input System ignores).
 */
@SuppressLint("ViewConstructor", "NewApi")
class CustomUnityPlayer(context: Activity, upl: IUnityPlayerLifecycleEvents?) : FrameLayout(context) {

    val player: UnityPlayerForActivityOrService = UnityPlayerForActivityOrService(context, upl)

    companion object {
        internal const val LOG_TAG = "CustomUnityPlayer"
        // Long-press → flip, detected here (not in Unity). A native postDelayed timer fires the
        // flip WHILE the finger is still down (immediate feedback) and works even when the embedded
        // view gets no MOVE/stationary samples during a still hold — an in-engine timer missed those.
        private const val LONG_PRESS_MS = 400L
        private const val LONG_PRESS_SLOP = 45f   // device px of allowed drift during the hold
    }

    init {
        // Unity 6 may auto-attach the player view to the activity; detach before re-parenting.
        (player.view.parent as? ViewGroup)?.removeView(player.view)
        addView(
            player.view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
    }

    // ---- delegate Unity player lifecycle (callers still use unityPlayer.pause(), etc.) ----
    fun pause() = player.pause()
    fun resume() = player.resume()
    fun unload() = player.unload()
    fun destroy() = player.destroy()
    fun quit() = player.destroy()
    fun windowFocusChanged(hasFocus: Boolean) = player.windowFocusChanged(hasFocus)

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        player.configurationChanged(newConfig)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        UnityPlayerUtils.resume()
        UnityPlayerUtils.pause()
        UnityPlayerUtils.resume()
    }

    // Flutter's virtual display withholds the initial ACTION_DOWN from the platform view; we only
    // see ACTION_MOVE/UP. Track gesture state so we can synthesize the missing DOWN.
    private var gestureActive = false
    private var gestureDownX = 0f
    private var gestureDownY = 0f
    private var gestureLastX = 0f
    private var gestureLastY = 0f
    private var gestureMaxMove = 0f
    private var longPressFired = false
    private val longPressRunnable = Runnable { fireLongPressFlip() }

    // Unity registers a touch press only for events from a real enumerated touchscreen device;
    // Flutter's synthesized events carry deviceId 0 (dropped). Find a real touchscreen id once.
    private val touchDeviceId: Int by lazy {
        val id = InputDevice.getDeviceIds().firstOrNull { devId ->
            val d = InputDevice.getDevice(devId)
            d != null && (d.sources and InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN
        } ?: -1
        android.util.Log.d(LOG_TAG, "touchDeviceId=$id")
        id
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        // Force a consistent (virtual) device id across the whole gesture; Flutter touches arrive
        // with deviceId 0, which Unity drops, and can be inconsistent between DOWN and MOVE.
        val norm = ev.copy(deviceId = touchDeviceId)
        when (norm.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startGesture(norm)
                feed(norm)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!gestureActive) { startGesture(norm); synthesizeDown(norm) }
                gestureLastX = norm.x; gestureLastY = norm.y
                val d = hypot((norm.x - gestureDownX).toDouble(), (norm.y - gestureDownY).toDouble()).toFloat()
                if (d > gestureMaxMove) gestureMaxMove = d
                if (gestureMaxMove > LONG_PRESS_SLOP) removeCallbacks(longPressRunnable) // it's a drag
                if (!longPressFired) feed(norm)
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                if (!gestureActive) { startGesture(norm); synthesizeDown(norm) }
                if (!longPressFired) feed(norm)   // if a flip already fired, the gesture was cancelled
                gestureActive = false
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                if (!gestureActive) { synthesizeDown(norm); gestureActive = true }
                if (!longPressFired) feed(norm)
                gestureActive = false
            }
            else -> feed(norm)
        }
        norm.recycle()
        return true
    }

    private fun startGesture(ev: MotionEvent) {
        gestureActive = true
        gestureDownX = ev.x; gestureDownY = ev.y
        gestureLastX = ev.x; gestureLastY = ev.y
        gestureMaxMove = 0f; longPressFired = false
        removeCallbacks(longPressRunnable)
        postDelayed(longPressRunnable, LONG_PRESS_MS)   // flip fires mid-hold, even with no MOVEs
    }

    /** Runs while the finger is still down: a held, near-still press → flip the selected piece. */
    private fun fireLongPressFlip() {
        if (!gestureActive || longPressFired || gestureMaxMove > LONG_PRESS_SLOP) return
        longPressFired = true
        feedCancelAt(gestureLastX, gestureLastY)   // abort Unity's gesture so it isn't a tap-rotate
        try {
            UnityPlayerUtils.postMessage("TangramHostBridge", "OnHostMessage", "{\"action\":\"flip\"}")
        } catch (t: Throwable) {
            android.util.Log.e(LOG_TAG, "flip postMessage failed: $t")
        }
    }

    /** Inject an ACTION_CANCEL so Unity discards the in-progress gesture without a tap. */
    private fun feedCancelAt(x: Float, y: Float) {
        val t = android.os.SystemClock.uptimeMillis()
        val c = MotionEvent.obtain(t, t, MotionEvent.ACTION_CANCEL, x, y, 0)
        c.source = InputDevice.SOURCE_TOUCHSCREEN
        val norm = c.copy(deviceId = touchDeviceId)
        feed(norm)
        norm.recycle()
        c.recycle()
    }

    /** Inject an ACTION_DOWN at the given event's location so Unity registers a press. */
    private fun synthesizeDown(template: MotionEvent) {
        val t = android.os.SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, template.x, template.y, template.metaState)
        down.source = InputDevice.SOURCE_TOUCHSCREEN
        val norm = down.copy(deviceId = touchDeviceId)
        feed(norm)
        norm.recycle()
        down.recycle()
    }

    /**
     * In Unity-as-a-Library the embedded SurfaceView's onTouchEvent never reaches Unity's input
     * pipeline (the activity belongs to Flutter), so view-tree dispatch is a no-op for input.
     * Feed events straight into Unity via UnityPlayer.injectEvent — the same call Unity makes
     * internally from its own onTouchEvent — and still pass them down the view tree.
     */
    private fun feed(ev: MotionEvent) {
        try {
            player.injectEvent(ev)
        } catch (t: Throwable) {
            android.util.Log.e(LOG_TAG, "injectEvent failed: $t")
        }
        super.dispatchTouchEvent(ev)
    }
}
