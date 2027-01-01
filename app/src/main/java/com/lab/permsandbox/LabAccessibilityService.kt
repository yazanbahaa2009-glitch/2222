package com.lab.permsandbox

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * Counts accessibility events emitted by this app only (see
 * res/xml/accessibility_service_config.xml). It never reads event text,
 * content descriptions, or any window/UI content.
 */
class LabAccessibilityService : AccessibilityService() {

    /** Type and timestamp only; never stores event text or UI content. */
    data class RecentEvent(val type: String, val timestampMs: Long)

    override fun onServiceConnected() {
        super.onServiceConnected()
        notificationTimeout = serviceInfo.notificationTimeout
        Log.i(
            TAG,
            "Service connected; event source restricted to $packageName" +
                ", notificationTimeout=$notificationTimeout"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Defensive guard: ignore anything not originating from this app.
        if (event == null || event.packageName != packageName) return

        val typeName = eventTypeName(event.eventType)
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> windowStateChangedCount.incrementAndGet()
            AccessibilityEvent.TYPE_VIEW_CLICKED -> viewClickedCount.incrementAndGet()
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> windowContentChangedCount.incrementAndGet()
        }

        val count = eventCount.incrementAndGet()
        val timestampMs = System.currentTimeMillis()
        synchronized(recentEvents) {
            recentEvents.addLast(RecentEvent(typeName, timestampMs))
            while (recentEvents.size > MAX_RECENT_EVENTS) {
                recentEvents.removeFirst()
            }
        }
        Log.i(TAG, "eventCount=$count type=$typeName timestampMs=$timestampMs")
    }

    override fun onInterrupt() {
        Log.i(TAG, "Service interrupted")
    }

    companion object {
        private const val TAG = "PermSandboxA11y"
        private const val MAX_RECENT_EVENTS = 5
        const val DEFAULT_NOTIFICATION_TIMEOUT = 100L

        /** Number of accessibility events seen in this process session. */
        val eventCount = AtomicLong(0)

        val windowStateChangedCount = AtomicLong(0)
        val viewClickedCount = AtomicLong(0)
        val windowContentChangedCount = AtomicLong(0)

        /** Configured notification timeout of the service. */
        @Volatile
        var notificationTimeout: Long = DEFAULT_NOTIFICATION_TIMEOUT

        private val recentEvents = ArrayDeque<RecentEvent>()

        fun eventTypeName(eventType: Int): String = when (eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "windowStateChanged"
            AccessibilityEvent.TYPE_VIEW_CLICKED -> "viewClicked"
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "windowContentChanged"
            else -> "other"
        }

        /** Counts per tracked event type, keyed by event type name. */
        fun eventTypeCountsSnapshot(): Map<String, Long> = linkedMapOf(
            "windowStateChanged" to windowStateChangedCount.get(),
            "viewClicked" to viewClickedCount.get(),
            "windowContentChanged" to windowContentChangedCount.get()
        )

        /** Most recent events (up to 5), oldest first. Type + timestamp only. */
        fun recentEventsSnapshot(): List<RecentEvent> = synchronized(recentEvents) {
            recentEvents.toList()
        }
    }
}
