package com.example.voiceapp3.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectionFramePolicyTest {
    @Test
    fun projectionUsesFullWindowAndLeavesDockAsOverlay() {
        val frame = ProjectionFramePolicy.fullWindow(1920f, 720f)

        assertEquals(0f, frame.x, 0f)
        assertEquals(0f, frame.y, 0f)
        assertEquals(1920f, frame.width, 0f)
        assertEquals(720f, frame.height, 0f)
    }

    @Test
    fun invalidWindowDimensionsDoNotProduceNegativeLayoutBounds() {
        val frame = ProjectionFramePolicy.fullWindow(-1f, 0f)

        assertEquals(0f, frame.width, 0f)
        assertEquals(0f, frame.height, 0f)
    }
}
