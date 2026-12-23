package com.damianogiusti.slowdowner.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * SlowDownerApp switches between one and two panes inside a BoxWithConstraints, so a resize can remove
 * an open menu during the layout. Compose 1.12.1 then laid out the closed menu and the app crashed with
 * "RootNodeOwner is already disposed" (DOWNSTEP-V, fixed in Compose 1.13.0).
 */
class PopupClosedByResizeTest {

    @Test
    fun `when a resize removes an open menu then the next frame draws without it`() {
        var openMenus = 0
        val scene = ImageComposeScene(width = 1000, height = 600) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                if (maxWidth >= 800.dp) {
                    Popup {
                        DisposableEffect(Unit) {
                            openMenus++
                            onDispose { openMenus-- }
                        }
                        Box(Modifier.size(100.dp))
                    }
                }
            }
        }
        try {
            scene.render()
            assertEquals(1, openMenus)

            scene.constraints = Constraints(maxWidth = 500, maxHeight = 600)
            scene.render(nanoTime = 16_000_000)

            assertEquals(0, openMenus)
        } finally {
            scene.close()
        }
    }
}
