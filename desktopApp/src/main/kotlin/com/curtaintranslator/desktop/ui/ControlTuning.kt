package com.curtaintranslator.desktop.ui

/**
 * Every constant the app wiring adds (controller, reading session, control window and panel), so stage
 * names, thread names and panel colours change in one place.
 */
internal object ControlTuning {
    /** `event=crash stage=<stage>` for a failure that escapes a coroutine of the controller's scope. */
    const val STAGE_CONTROLLER = "controller"
    /** ... of one curtain epoch's scope (the controller's job plus the scroll signal). */
    const val STAGE_CURTAIN_EPOCH = "curtain_epoch"
    /** ... of one reading session's scope (capture loop, scan coordinator, status updates). */
    const val STAGE_READING_SESSION = "reading_session"
    /** ... of the control window's scope (state and health rendering on the EDT). */
    const val STAGE_CONTROL_WINDOW = "control_window"

    /** Closes the controller when the control window closes, then exits. */
    const val SHUTDOWN_THREAD = "curtain-shutdown"
    /** The JVM shutdown hook: closes the controller, then flushes the session log. */
    const val SHUTDOWN_HOOK_THREAD = "curtain-shutdown-hook"
}
