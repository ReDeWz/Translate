package com.curtaintranslator.desktop.recording

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext

/** A prepared session owns an empty directory until the EDT accepts it. */
internal fun prepareRecordingAsync(
    scope: CoroutineScope,
    prepare: () -> RecordingSession,
    accept: (Result<RecordingSession>) -> Boolean,
): Job = scope.launch(Dispatchers.IO) {
    val prepared = runCatching(prepare)
    var accepted = false
    try {
        withContext(Dispatchers.Swing) { accepted = accept(prepared) }
    } finally {
        if (!accepted) prepared.getOrNull()?.discardRejected()
    }
}
