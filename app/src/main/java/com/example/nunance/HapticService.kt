package com.example.nunance

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * Architecture: "Hover Pre-Trigger + Steady Volume"
 *
 * KEY INSIGHT: S-Pen ALWAYS generates HOVER events before touching.
 * TYPE_VIEW_HOVER_EXIT fires ~10-20ms BEFORE ACTION_DOWN.
 * We use this to PRE-TRIGGER audio, so when the touch arrives,
 * sound is already playing → perceived delay ≈ 0ms.
 *
 * Timeline comparison:
 *   Old: Touch → [50ms pipeline] → Play sound → Hear = 50-80ms delay
 *   New: Hover → Pre-trigger 4% → Touch → Boost to 22% = ~0ms perceived
 *
 * Volume strategy:
 *   - STEADY base volume during writing (no erratic jumps)
 *   - Gentle ±3% smoothed modulation for subtle texture
 *   - Touch gate blocks ALL background noise
 */
class HapticService : AccessibilityService() {

    companion object {
        private const val TAG = "HapticService"

        // Volume levels (tuned for natural pencil feel)
        private const val PRE_TRIGGER_VOL = 0.04f   // Barely audible — primes perception
        private const val WRITING_VOL = 0.22f        // Steady base during writing
        private const val MODULATION_HALF = 0.03f    // ±3% subtle texture
        private const val HAPTIC_BASE = 0.12f        // Gentle haptic during writing
    }

    private lateinit var vibrator: Vibrator
    private var audioEngine: LowLatencyAudioEngine? = null

    // ── State ───────────────────────────────────────────────────────
    private var isUserTouching = false
    private var isPenNearby = false       // S-Pen hover detected

    // ── Smoothed modulation ─────────────────────────────────────────
    // Instead of mapping event frequency → volume (erratic, wrong),
    // we use heavy exponential smoothing for SUBTLE texture only.
    private var smoothedRate = 0f
    private var lastEventTime = 0L
    private var lastFeedbackTime = 0L

    private val handler = Handler(Looper.getMainLooper())

    private val silenceRunnable = Runnable {
        audioEngine?.setVolume(0f)
        Log.d(TAG, "→ Silence")
    }

    // Cancel hover pre-trigger if no touch follows
    private val preTriggerCancelRunnable = Runnable {
        if (!isUserTouching) {
            audioEngine?.setVolume(0f)
            isPenNearby = false
        }
    }

    // Safety: force silence if TOUCH_END is missed
    private val touchTimeoutRunnable = Runnable {
        Log.d(TAG, "Touch timeout — forcing silence")
        isUserTouching = false
        isPenNearby = false
        smoothedRate = 0f
        audioEngine?.setVolume(0f)
    }

    private val FALLBACK_VIB =
        VibrationEffect.createOneShot(8, VibrationEffect.DEFAULT_AMPLITUDE)

    // ── Event Router ────────────────────────────────────────────────

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val eventType = event?.eventType ?: return
        val now = System.currentTimeMillis()

        when (eventType) {

            // ═══ HOVER: S-Pen is approaching the screen ═══
            AccessibilityEvent.TYPE_VIEW_HOVER_ENTER -> {
                isPenNearby = true
            }

            AccessibilityEvent.TYPE_VIEW_HOVER_EXIT -> {
                // HOVER_EXIT fires ~10-20ms BEFORE touch.
                // This is our pre-trigger window.
                if (!isUserTouching) {
                    isPenNearby = true
                    handler.removeCallbacks(silenceRunnable)
                    handler.removeCallbacks(preTriggerCancelRunnable)

                    // Pre-trigger: barely audible, but audio pipeline is now HOT
                    audioEngine?.setVolume(PRE_TRIGGER_VOL)

                    // Cancel if no touch within 80ms (was just hovering between views)
                    handler.postDelayed(preTriggerCancelRunnable, 80)

                    Log.d(TAG, "HOVER_EXIT → Pre-trigger ${(PRE_TRIGGER_VOL * 100).toInt()}%")
                }
            }

            // ═══ TOUCH START: Pen/finger landed ═══
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> {
                isUserTouching = true
                smoothedRate = 10f  // Start at mid-range
                lastEventTime = now

                handler.removeCallbacks(silenceRunnable)
                handler.removeCallbacks(preTriggerCancelRunnable)
                handler.removeCallbacks(touchTimeoutRunnable)
                handler.postDelayed(touchTimeoutRunnable, 5000)

                // Instant boost from pre-trigger (4%) to writing level (22%)
                // If pre-trigger was active, perceived delay ≈ 0ms
                // If no pre-trigger, the AudioTrack attack smoothing handles it (~8ms)
                audioEngine?.setVolume(WRITING_VOL)
                triggerHaptic(0.15f)

                Log.d(TAG, "Touch START → Writing vol " +
                        "${(WRITING_VOL * 100).toInt()}% " +
                        "(pre-triggered: $isPenNearby)")
            }

            // ═══ TOUCH END: Pen/finger lifted ═══
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_END -> {
                isUserTouching = false
                isPenNearby = false
                smoothedRate = 0f

                handler.removeCallbacks(touchTimeoutRunnable)
                handler.removeCallbacks(silenceRunnable)
                // Short fade — we KNOW touch ended
                handler.postDelayed(silenceRunnable, 60)

                Log.d(TAG, "Touch END → Fading out")
            }

            // ═══ CONTENT EVENTS: Subtle modulation while touching ═══
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {

                // ── Gate: only during active touch ──
                if (!isUserTouching) {
                    // Fallback for devices that don't fire TOUCH_INTERACTION events
                    if (eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                        eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
                    ) {
                        isUserTouching = true
                        smoothedRate = 10f
                        lastEventTime = now
                        handler.removeCallbacks(touchTimeoutRunnable)
                        handler.postDelayed(touchTimeoutRunnable, 5000)
                        audioEngine?.setVolume(WRITING_VOL)
                    } else {
                        return // ← Background noise: ignored
                    }
                }

                // Throttle (200 Hz max)
                if (now - lastFeedbackTime < 5L) return
                lastFeedbackTime = now

                // ── Gentle modulation (NOT the old erratic approach) ──
                // Calculate instant event rate
                val dt = (now - lastEventTime).coerceAtLeast(1)
                lastEventTime = now
                val instantRate = (1000f / dt).coerceAtMost(60f)

                // HEAVY exponential smoothing: 90% old + 10% new
                // This makes changes very gradual — no jumping
                smoothedRate = smoothedRate * 0.90f + instantRate * 0.10f

                // Map smoothed rate to tiny modulation around base
                //   5 eps → -0.03 (slightly softer = nét thanh)
                //  30 eps → +0.03 (slightly louder = nét đậm)
                val normalized = ((smoothedRate - 5f) / 25f).coerceIn(0f, 1f)
                val modulation = (normalized - 0.5f) * (MODULATION_HALF * 2)
                val volume = (WRITING_VOL + modulation).coerceIn(0.14f, 0.30f)

                handler.removeCallbacks(silenceRunnable)
                audioEngine?.setVolume(volume)
                handler.postDelayed(silenceRunnable, 150)

                // Gentle haptic (constant feel, slight variation)
                triggerHaptic(HAPTIC_BASE + normalized * 0.06f)
            }
        }
    }

    // ── Haptic ──────────────────────────────────────────────────────

    private fun triggerHaptic(intensity: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                vibrator.vibrate(
                    VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity)
                        .compose()
                )
            } catch (e: Exception) {
                vibrator.vibrate(FALLBACK_VIB)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(FALLBACK_VIB)
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(8)
        }
    }

    override fun onInterrupt() {}

    // ── Lifecycle ───────────────────────────────────────────────────

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "Service connected")

        val info = serviceInfo ?: AccessibilityServiceInfo()

        info.eventTypes =
            // Hover events: pre-trigger for S-Pen
            AccessibilityEvent.TYPE_VIEW_HOVER_ENTER or
            AccessibilityEvent.TYPE_VIEW_HOVER_EXIT or
            // Touch gate
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START or
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_END or
            // Content events for modulation
            AccessibilityEvent.TYPE_VIEW_SCROLLED or
            AccessibilityEvent.TYPE_VIEW_CLICKED or
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED or
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED

        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.flags = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        info.notificationTimeout = 0  // Deliver events ASAP
        serviceInfo = info

        // Vibrator
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager =
                getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibratorManager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as Vibrator
        }

        // Audio engine
        audioEngine = LowLatencyAudioEngine(this).also { engine ->
            if (engine.initialize(R.raw.pencil_scratch_01)) {
                Log.d(TAG, "Audio engine ready — hover pre-trigger enabled")
            } else {
                Log.e(TAG, "Audio engine FAILED")
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Log.d(TAG, "Service unbinding")
        handler.removeCallbacksAndMessages(null)
        try {
            audioEngine?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing audio engine", e)
        }
        audioEngine = null
        return super.onUnbind(intent)
    }
}
