package jp.nuits.echomuse.ui

/**
 * Width/label policy for the gear settings screen.
 *
 * The round Echo Spot panel is 480x480. Its settings ScrollView is placed
 * at x=36 with width 408 and the scrolling content has 36px side padding,
 * leaving a 336px chord-safe column for each row. Long row titles therefore
 * get their own stacked line (wrap to two lines, then auto-shrink/ellipsize)
 * and option buttons get an explicit maximum width instead of being allowed
 * to squeeze the title or run past the circle.
 */
internal object SettingsLayoutPolicy {
    const val ROUND_PANEL_PX = 480
    const val ROUND_SCROLL_X_PX = 36
    const val ROUND_SCROLL_WIDTH_PX = 408
    const val ROUND_CONTENT_SIDE_PADDING_PX = 36
    const val ROUND_CONTENT_WIDTH_PX =
        ROUND_SCROLL_WIDTH_PX - 2 * ROUND_CONTENT_SIDE_PADDING_PX // 336
    const val ROUND_OPTION_GAP_PX = 8

    /** Minimum room kept for a status label beside option buttons. */
    const val ROUND_STATUS_MIN_WIDTH_PX = 72

    /**
     * Maximum width for each of [optionCount] option buttons in one round
     * row. [hasStatus] reserves [ROUND_STATUS_MIN_WIDTH_PX] for the status
     * label on the same controls line; the status itself is weighted and
     * wraps/auto-shrinks in whatever room remains.
     */
    fun roundOptionMaxWidthPx(optionCount: Int, hasStatus: Boolean = false): Int {
        val count = optionCount.coerceAtLeast(1)
        val reserved = if (hasStatus) ROUND_STATUS_MIN_WIDTH_PX else 0
        val gaps = ROUND_OPTION_GAP_PX * count
        // A lone action beside a status (Change / Re-pair / Import …) is
        // capped at half the column so a long translation cannot starve
        // the status text it sits next to.
        val cap = if (hasStatus && count == 1) ROUND_CONTENT_WIDTH_PX / 2
        else ROUND_CONTENT_WIDTH_PX
        return ((ROUND_CONTENT_WIDTH_PX - reserved - gaps) / count)
            .coerceIn(56, cap)
    }

    /** Total controls-line width if every option used its maximum. */
    fun roundControlsWidthPx(optionCount: Int, hasStatus: Boolean = false): Int {
        val count = optionCount.coerceAtLeast(1)
        val reserved = if (hasStatus) ROUND_STATUS_MIN_WIDTH_PX else 0
        return reserved + count * roundOptionMaxWidthPx(count, hasStatus) +
            ROUND_OPTION_GAP_PX * count
    }

    /**
     * Chat-picker row label. The selected destination is the default for
     * future calls, so it carries both a check and the localized default
     * label; unselected rows stay plain (apart from an optional kind label
     * such as "Side chat" used to disambiguate a name).
     */
    fun chatPickerLabel(
        name: String,
        selected: Boolean,
        defaultLabel: String,
        kindLabel: String? = null,
    ): String {
        val base = if (kindLabel.isNullOrBlank()) name else "$name ($kindLabel)"
        return if (selected) "✓ $base · $defaultLabel" else base
    }

    /** Settings-row chat button label: current default plus picker affordance. */
    fun chatButtonLabel(name: String, defaultLabel: String): String =
        "✓ $name · $defaultLabel  ▾"
}
