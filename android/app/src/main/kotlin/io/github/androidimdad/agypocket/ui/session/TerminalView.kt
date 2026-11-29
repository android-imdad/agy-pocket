package io.github.androidimdad.agypocket.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.protocol.Screen
import io.github.androidimdad.agypocket.ui.terminal.RenderedScreen
import io.github.androidimdad.agypocket.ui.terminal.ScreenRenderer
import io.github.androidimdad.agypocket.ui.terminal.TerminalPalette
import kotlinx.coroutines.flow.first

private val Palette = TerminalPalette()

/**
 * Monospace mirror of the Mac terminal. The grid is laid out `cols` cells wide and
 * scrolls both ways; it starts scrolled to the bottom, where agy draws its cards.
 */
@Composable
fun TerminalView(screen: Screen?, modifier: Modifier = Modifier) {
    val rendered = remember(screen) { screen?.let { ScreenRenderer.render(it, Palette) } }
    val text = remember(rendered) { rendered?.toAnnotatedString() }
    val style = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        color = Color(Palette.foreground),
    )
    val measurer = rememberTextMeasurer()
    val cellWidthPx = remember(measurer) { measurer.measure("M".repeat(20), style).size.width / 20f }
    val gridWidth = with(LocalDensity.current) { (cellWidthPx * (rendered?.cols ?: 80)).toDp() }
    val vertical = rememberScrollState()
    val horizontal = rememberScrollState()

    LaunchedEffect(Unit) {
        val max = snapshotFlow { vertical.maxValue }.first { it in 1 until Int.MAX_VALUE }
        vertical.scrollTo(max)
    }

    Box(
        modifier
            .background(Color(Palette.background))
            .verticalScroll(vertical)
            .horizontalScroll(horizontal),
    ) {
        if (text == null) {
            Text(
                stringResource(R.string.terminal_waiting),
                style = style,
                modifier = Modifier.padding(8.dp),
            )
        } else {
            Text(
                text,
                style = style,
                softWrap = false,
                modifier = Modifier.padding(6.dp).width(gridWidth),
            )
        }
    }
}

private fun RenderedScreen.toAnnotatedString(): AnnotatedString = buildAnnotatedString {
    append(text)
    for (range in ranges) {
        addStyle(
            SpanStyle(
                color = Color(range.foreground),
                background = range.background?.let { Color(it) } ?: Color.Unspecified,
                fontWeight = if (range.bold) FontWeight.Bold else null,
                fontStyle = if (range.italic) FontStyle.Italic else null,
                textDecoration = if (range.underline) TextDecoration.Underline else null,
            ),
            range.start,
            range.end,
        )
    }
}
