package app.mjolnir.android.ui

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test

/** The phone's Server settings rows: a row's *Move to…* and *Lock…* are never squeezed; they go below the title instead. */
class ServerSettingsLayoutTest {
    @Test fun buttonsBesideTheTitleOnlyWhenItKeepsRoom() {
        // 360 px row, buttons 160 px: the title keeps 200 px, at least the minimum of 120.
        assertTrue(buttonsBesideTitle(rowPx = 360, buttonsPx = 160, minTitlePx = 120))
        // A narrow row (or a large font): the title would get 60 px, so the buttons take a line of their own.
        assertFalse(buttonsBesideTitle(rowPx = 220, buttonsPx = 160, minTitlePx = 120))
        // Buttons wider than the row never go beside it.
        assertFalse(buttonsBesideTitle(rowPx = 150, buttonsPx = 200, minTitlePx = 0))
        assertTrue(buttonsBesideTitle(rowPx = 280, buttonsPx = 160, minTitlePx = 120))
    }
}
