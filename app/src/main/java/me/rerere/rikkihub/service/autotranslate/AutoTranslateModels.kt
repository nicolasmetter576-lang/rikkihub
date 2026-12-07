package me.rerere.rikkihub.service.autotranslate

internal enum class AutoWatchPhase {
    IDLE,
    SELECTING,
    STARTING,
    WATCHING,
    PAUSED,
}

internal enum class PauseReason {
    USER,
    FULL_TEXT_READER,
    SCREEN_OFF,
    WINDOW_LOST,
    OCCLUDED,
    ROTATION,
    MANUAL_CAPTURE,
    VISION_CONSENT_NEEDED,
    GEOMETRY_UNVERIFIED,
    CLEAN_FRAME_FAILED,
}

internal enum class AutoTranslateDisplayMode {
    PER_BLOCK,
    WHOLE_REGION,
}

internal data class RegionRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val isEmpty: Boolean get() = right <= left || bottom <= top
    val area: Long get() = width.toLong() * height.toLong()

    fun intersect(other: RegionRect): RegionRect? {
        val l = maxOf(left, other.left)
        val t = maxOf(top, other.top)
        val r = minOf(right, other.right)
        val b = minOf(bottom, other.bottom)
        return if (r > l && b > t) RegionRect(l, t, r, b) else null
    }

    fun intersects(other: RegionRect): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    fun contains(other: RegionRect, tolerancePx: Int = 0): Boolean =
        other.left >= left - tolerancePx &&
            other.top >= top - tolerancePx &&
            other.right <= right + tolerancePx &&
            other.bottom <= bottom + tolerancePx
}

internal data class RenderedTextBlock(
    val sourceText: String,
    val translatedText: String,
    val leftPx: Float,
    val topPx: Float,
    val rightPx: Float,
    val bottomPx: Float,
    val bgColor: Int,
    val textColor: Int,
)

internal data class RenderedFrameSnapshot(
    val blocks: List<RenderedTextBlock>,
    val wholeRegionText: String,
    val wholeBgColor: Int,
    val wholeTextColor: Int,
    val forceWholeRegion: Boolean = false,
)

internal data class AutoWatchUiState(
    val phase: AutoWatchPhase = AutoWatchPhase.IDLE,
    val pauseReasons: Set<PauseReason> = emptySet(),
    val region: RegionRect? = null,
    val displayMode: AutoTranslateDisplayMode = AutoTranslateDisplayMode.PER_BLOCK,
    val isProcessing: Boolean = false,
    val errorHint: String? = null,
    val snapshot: RenderedFrameSnapshot? = null,
) {
    val isActive: Boolean get() = phase != AutoWatchPhase.IDLE
    val isPaused: Boolean get() = phase == AutoWatchPhase.PAUSED
    val isWatching: Boolean get() = phase == AutoWatchPhase.WATCHING
    val effectiveWholeRegion: Boolean
        get() = displayMode == AutoTranslateDisplayMode.WHOLE_REGION || snapshot?.forceWholeRegion == true
}
