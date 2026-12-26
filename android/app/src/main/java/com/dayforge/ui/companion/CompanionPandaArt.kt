package com.dayforge.ui.companion

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.Group
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.RenderVectorGroup
import androidx.compose.ui.graphics.vector.VectorGroup
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.vectorResource

/** Only the named joints move. Books, pages, beads and the cushion stay anchored
 * in the original 96-unit viewport. The host supplies a reversible 0..1 excursion. */
@Composable
internal fun pandaMotionPainter(@DrawableRes drawable: Int, motion: Float): Painter {
    val image = ImageVector.vectorResource(drawable)
    // If future artwork adds a top-level path, keep the whole still image.
    if (image.root.any { it !is VectorGroup }) return rememberVectorPainter(image)
    return rememberVectorPainter(
        defaultWidth = image.defaultWidth, defaultHeight = image.defaultHeight,
        viewportWidth = image.viewportWidth, viewportHeight = image.viewportHeight,
        autoMirror = false
    ) { _, _ ->
        for (node in image.root) {
            val part = node as VectorGroup
            val joint = joints[part.name]
            val amount = if (joint?.follows == true) motion * motion else motion
            Group(
                name = part.name,
                rotation = part.rotation + (joint?.degrees ?: 0f) * amount,
                pivotX = part.pivotX, pivotY = part.pivotY,
                scaleX = part.scaleX, scaleY = part.scaleY,
                translationX = part.translationX + (joint?.x ?: 0f) * amount,
                translationY = part.translationY + (joint?.y ?: 0f) * amount,
                clipPathData = part.clipPathData
            ) { RenderVectorGroup(part, emptyMap()) }
        }
    }
}

private class Joint(val degrees: Float = 0f, val x: Float = 0f, val y: Float = 0f, val follows: Boolean = false)

private val joints = mapOf(
    "reading_head" to Joint(5f, x = 1.3f, y = -1.4f),
    "resting_paws" to Joint(3f, x = 1.7f, y = 1f, follows = true),
    "sleeping_head" to Joint(-5f, x = -2f, y = 1.5f),
    "shoulders" to Joint(-4f, x = -1f, y = 1.5f),
    "curled_tail" to Joint(-3f, follows = true),
    "writing_head" to Joint(3f, x = -1.5f, follows = true),
    "pencil_paw" to Joint(-9f, y = -1.5f),
    "page_paw" to Joint(x = -2.5f, y = -1.5f, follows = true),
    "counting_head" to Joint(4f, x = 1.5f, y = 1f, follows = true),
    "poised_paw" to Joint(7f, x = -1.5f, y = 2f)
)
