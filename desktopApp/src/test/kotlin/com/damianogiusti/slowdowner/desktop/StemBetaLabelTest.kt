package com.damianogiusti.slowdowner.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import com.damianogiusti.slowdowner.domain.stems.StemKind
import com.damianogiusti.slowdowner.domain.stems.TrackMode
import com.damianogiusti.slowdowner.ui.resources.Res
import com.damianogiusti.slowdowner.ui.resources.stem_drums
import com.damianogiusti.slowdowner.ui.resources.stem_vocals
import com.damianogiusti.slowdowner.ui.stems.InstrumentRow
import com.damianogiusti.slowdowner.ui.stems.InstrumentsActions
import com.damianogiusti.slowdowner.ui.stems.InstrumentsCard
import com.damianogiusti.slowdowner.ui.stems.InstrumentsUiState
import com.damianogiusti.slowdowner.ui.stems.StemDeprecatedDialog
import com.damianogiusti.slowdowner.ui.stems.StemModelDialog
import com.damianogiusti.slowdowner.ui.theme.SlowDownerTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** The stem separation ships as a beta: where it is offered or shown, the label is there once. */
@OptIn(ExperimentalTestApi::class)
class StemBetaLabelTest {

    @Test
    fun `when the Instruments card shows then its Instruments switch carries the beta label`() = runComposeUiTest {
        setContent {
            SlowDownerTheme {
                InstrumentsCard(
                    state = InstrumentsUiState.Ready(
                        trackId = "1",
                        mode = TrackMode.FULL_TRACK,
                        isSwitching = false,
                        stems = listOf(
                            InstrumentRow(StemKind.VOCALS, Res.string.stem_vocals, 0.8f),
                            InstrumentRow(StemKind.DRUMS, Res.string.stem_drums, 0.5f),
                        ),
                    ),
                    actions = InstrumentsActions({}, { _, _ -> }, {}, {}),
                )
            }
        }

        assertEquals(1, onAllNodesWithText(BETA, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `when the model download dialog shows then its title carries the beta label`() = runComposeUiTest {
        setContent { SlowDownerTheme { StemModelDialog(isDeprecatedPlatform = false, onDownload = {}, onDismiss = {}) } }

        assertEquals(1, onAllNodesWithText(BETA, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `when the Intel Mac dialog shows then its title carries the beta label`() = runComposeUiTest {
        setContent { SlowDownerTheme { StemDeprecatedDialog(onConfirm = {}, onDismiss = {}) } }

        assertEquals(1, onAllNodesWithText(BETA, useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    private companion object {
        // The same in every locale.
        const val BETA = "BETA"
    }
}
