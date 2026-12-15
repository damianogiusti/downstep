package com.damianogiusti.slowdowner.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GraphicsLibraryTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `the library of the test run loads`() {
        assertNull(GraphicsLibrary.load())
    }

    @Test
    fun `a dev run without a library folder is a failed load`() {
        assertEquals(GraphicsLibrary.LOAD_FAILED, GraphicsLibrary.reason(libraryFolder = null))
    }

    @Test
    fun `a library folder without skiko's library is a missing file`() {
        folder.newFile("sdengine.dll")
        folder.newFile("skiko-windows-x64.dll.sha256")

        assertEquals(GraphicsLibrary.MISSING, GraphicsLibrary.reason(folder.root.path))
    }

    @Test
    fun `a library that is there but does not load is a failed load`() {
        // Off Windows there is no policy to ask about: only the file's presence counts.
        folder.newFile("libskiko-macos-arm64.dylib")

        assertEquals(GraphicsLibrary.LOAD_FAILED, GraphicsLibrary.reason(folder.root.path))
    }

    @Test
    fun `a folder that does not exist is a missing file`() {
        assertEquals(GraphicsLibrary.MISSING, GraphicsLibrary.reason(folder.root.resolve("gone").path))
    }
}
