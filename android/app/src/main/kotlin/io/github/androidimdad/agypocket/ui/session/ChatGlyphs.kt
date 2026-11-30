package io.github.androidimdad.agypocket.ui.session

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Glyphs the session screen needs that material-icons-core does not have, on the 24-unit
 * grid of Material icons. Drawn black; Icon tints them. The keyboard, copy, document and
 * question paths are the Material icons' own (Apache 2.0, like material-icons-core).
 */
internal object ChatGlyphs {
    /** agy's mark in the chat: a four-pointed sparkle. */
    val Agy: ImageVector by lazy {
        filled("agy", "M12 2C12.9 7.3 16.7 11.1 22 12C16.7 12.9 12.9 16.7 12 22C11.1 16.7 7.3 12.9 2 12C7.3 11.1 11.1 7.3 12 2Z")
    }

    val Keyboard: ImageVector by lazy {
        filled(
            "keyboard",
            "M20 5H4c-1.1 0-1.99.9-1.99 2L2 17c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm-9 3h2v2h-2V8zm0 3h2v2h-2v-2z" +
                "M8 8h2v2H8V8zm0 3h2v2H8v-2zm-1 2H5v-2h2v2zm0-3H5V8h2v2zm9 7H8v-2h8v2zm0-4h-2v-2h2v2zm0-3h-2V8h2v2z" +
                "m3 3h-2v-2h2v2zm0-3h-2V8h2v2z",
        )
    }

    val Copy: ImageVector by lazy {
        filled(
            "copy",
            "M16 1H4c-1.1 0-2 .9-2 2v14h2V3h12V1zm3 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7" +
                "c0-1.1-.9-2-2-2zm0 16H8V7h11v14z",
        )
    }

    val Document: ImageVector by lazy {
        filled(
            "document",
            "M14 2H6c-1.1 0-1.99.9-1.99 2L4 20c0 1.1.89 2 1.99 2H18c1.1 0 2-.9 2-2V8l-6-6zm2 16H8v-2h8v2z" +
                "m0-4H8v-2h8v2zm-3-5V3.5L18.5 9H13z",
        )
    }

    /** A question mark, for agy's question tool and question cards. */
    val Question: ImageVector by lazy {
        filled(
            "question",
            "M11.07 12.85c.77-1.39 2.25-2.21 3.11-3.44.91-1.29.4-3.7-2.18-3.7-1.69 0-2.52 1.28-2.87 2.34L6.54 6.96" +
                "C7.25 4.83 9.18 3 11.99 3c2.35 0 3.96 1.07 4.78 2.41.7 1.15 1.11 3.3.03 4.9-1.2 1.77-2.35 2.31-2.97 3.45" +
                "-.25.46-.35.76-.35 2.24h-2.89c-.01-.78-.13-2.05.48-3.15zM14 20c0 1.1-.9 2-2 2s-2-.9-2-2 .9-2 2-2 2 .9 2 2z",
        )
    }

    /** A shell prompt, `>_`, for command tools and command cards. */
    val Terminal: ImageVector by lazy {
        stroked("terminal") {
            moveTo(5f, 7f)
            lineTo(10f, 12f)
            lineTo(5f, 17f)
            moveTo(12.5f, 17f)
            lineTo(19f, 17f)
        }
    }

    private fun filled(name: String, pathData: String): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(addPathNodes(pathData), fill = SolidColor(Color.Black))
            .build()

    private fun stroked(name: String, block: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = block,
            )
            .build()
}
