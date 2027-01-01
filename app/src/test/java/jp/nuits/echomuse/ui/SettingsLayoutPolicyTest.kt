package jp.nuits.echomuse.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLayoutPolicyTest {
    @Test fun roundColumnIsChordSafe336() {
        assertEquals(480, SettingsLayoutPolicy.ROUND_PANEL_PX)
        assertEquals(336, SettingsLayoutPolicy.ROUND_CONTENT_WIDTH_PX)
        // Scroll view itself stays inside the 480 circle width.
        assertTrue(
            SettingsLayoutPolicy.ROUND_SCROLL_X_PX +
                SettingsLayoutPolicy.ROUND_SCROLL_WIDTH_PX <=
                SettingsLayoutPolicy.ROUND_PANEL_PX,
        )
    }

    @Test fun optionMaxWidthsFitTheRoundColumn() {
        // Lone fill option (chat destination), pairs (mode/language),
        // triples (sensitivity), quads (call limit).
        assertEquals(328, SettingsLayoutPolicy.roundOptionMaxWidthPx(1))
        assertEquals(160, SettingsLayoutPolicy.roundOptionMaxWidthPx(2))
        assertEquals(104, SettingsLayoutPolicy.roundOptionMaxWidthPx(3))
        assertEquals(76, SettingsLayoutPolicy.roundOptionMaxWidthPx(4))
        for (count in 1..4) {
            assertTrue(
                SettingsLayoutPolicy.roundControlsWidthPx(count) <=
                    SettingsLayoutPolicy.ROUND_CONTENT_WIDTH_PX,
            )
        }
    }

    @Test fun statusRowsReserveRoomForTheStatusLabel() {
        // Lone action beside a status is capped at half the column.
        assertEquals(
            168,
            SettingsLayoutPolicy.roundOptionMaxWidthPx(1, hasStatus = true),
        )
        // Update row: status + channel + check/update.
        assertEquals(
            124,
            SettingsLayoutPolicy.roundOptionMaxWidthPx(2, hasStatus = true),
        )
        // Custom wake row: status + default/custom/add.
        assertEquals(
            80,
            SettingsLayoutPolicy.roundOptionMaxWidthPx(3, hasStatus = true),
        )
        for (count in 1..3) {
            assertTrue(
                SettingsLayoutPolicy.roundControlsWidthPx(count, hasStatus = true) <=
                    SettingsLayoutPolicy.ROUND_CONTENT_WIDTH_PX,
            )
        }
    }

    @Test fun chatPickerMarksOnlyTheSelectedDefault() {
        assertEquals(
            "✓ echo雑談 · 既定",
            SettingsLayoutPolicy.chatPickerLabel("echo雑談", true, "既定"),
        )
        assertEquals(
            "メイン",
            SettingsLayoutPolicy.chatPickerLabel("メイン", false, "既定"),
        )
        // Name colliding with the localized Main label keeps its kind.
        assertEquals(
            "メイン (サイドチャット)",
            SettingsLayoutPolicy.chatPickerLabel(
                "メイン", false, "既定", kindLabel = "サイドチャット",
            ),
        )
        assertEquals(
            "✓ Main · Default  ▾",
            SettingsLayoutPolicy.chatButtonLabel("Main", "Default"),
        )
    }
}
