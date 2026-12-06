package com.example.voiceapp3.ui

/** Pixel bounds for the projection texture overlay inside the shell root. */
internal data class ProjectionFrameBounds(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
)

/**
 * CarPlay / Android Auto use the whole shell window. The dock is a later sibling
 * in the view hierarchy and floats above this frame; it must not reduce the video bounds.
 */
internal object ProjectionFramePolicy {
    fun fullWindow(widthPx: Float, heightPx: Float): ProjectionFrameBounds =
        ProjectionFrameBounds(
            x = 0f,
            y = 0f,
            width = widthPx.coerceAtLeast(0f),
            height = heightPx.coerceAtLeast(0f),
        )
}
