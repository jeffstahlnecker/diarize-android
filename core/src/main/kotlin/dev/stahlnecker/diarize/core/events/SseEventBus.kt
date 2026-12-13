package dev.stahlnecker.diarize.core.events

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class SseFrame(
    val event: String,
    val dataJson: String,
) {
    fun wireFormat(): String = "event: $event\ndata: $dataJson\n\n"
}

class SseEventBus {
    private val _events = MutableSharedFlow<SseFrame>(
        replay = 0,
        extraBufferCapacity = 128,
    )
    val events: SharedFlow<SseFrame> = _events.asSharedFlow()

    fun emit(event: String, dataJson: String) {
        _events.tryEmit(SseFrame(event, dataJson))
    }
}
