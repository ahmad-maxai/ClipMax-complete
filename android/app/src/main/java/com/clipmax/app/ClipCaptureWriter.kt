package com.clipmax.app

/** Persists one complete ClipMax item for captured text without arbitrary character-length truncation or card chunking. */
internal object ClipCaptureWriter {
    fun saveToCards(
        store: ClipStore,
        text: CharSequence,
        sourceLabel: String,
        timeLabel: String,
        capturedAt: Long = System.currentTimeMillis(),
        onSaved: (ClipItem) -> Unit = {}
    ): Int {
        require(sourceLabel.length <= 40)
        val title = "$sourceLabel · $timeLabel"
        val item = store.save(null, title, text.toString(), pinned = false, savedAt = capturedAt)
        onSaved(item)
        return 1
    }
}
