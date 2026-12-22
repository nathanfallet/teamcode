package me.nathanfallet.teamcode.companion.presentation.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.parseMarkdown
import me.nathanfallet.teamcode.companion.presentation.components.ConfirmingLinks
import me.nathanfallet.teamcode.companion.presentation.theme.TeamCode
import me.nathanfallet.teamcode.companion.presentation.transcript.transcriptMarkdownComponents
import me.nathanfallet.teamcode.companion.resources.Res
import me.nathanfallet.teamcode.companion.resources.waits_show_less
import me.nathanfallet.teamcode.companion.resources.waits_show_more
import org.jetbrains.compose.resources.stringResource

/** About six lines of the body's 13 sp text: what a collapsed body shows before "Show more". */
private val CollapsedBodyHeight = 120.dp

/**
 * The body of a wait, rendered as Markdown (the agent writes all the details of its request there) in the card's muted
 * 13 sp text. A body taller than [CollapsedBodyHeight] is clipped there with a "Show more" under it that expands it, and
 * "Show less" folds it back; a body that fits has no control. The Markdown is parsed while composing and measured at its
 * full height in the same pass that decides whether to clip and whether to offer the control, so the first measure is the
 * final one (a row growing a frame later makes the list jump while scrolling). The state is kept per wait [id], so it
 * survives the card leaving the list and coming back. Links open only after confirmation, like in agent text.
 */
@Composable
internal fun WaitBody(id: String, text: String, modifier: Modifier = Modifier) {
    val colors = TeamCode.colors
    var expanded by rememberSaveable(id) { mutableStateOf(false) }
    val parsed = remember(text) { parseMarkdown(text) }
    val components = remember { transcriptMarkdownComponents() }
    val body = TextStyle(fontSize = 13.sp, lineHeight = 19.sp, color = colors.muted)
    val heading = body.copy(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, color = colors.text)
    val markdownColors = markdownColor(text = colors.muted)
    val typography = markdownTypography(
        h1 = heading, h2 = heading, h3 = heading, h4 = heading.copy(fontSize = 13.sp), h5 = heading.copy(fontSize = 13.sp), h6 = heading.copy(fontSize = 13.sp),
        text = body, paragraph = body, ordered = body, bullet = body, list = body,
    )
    ConfirmingLinks {
        SubcomposeLayout(modifier.fillMaxWidth().clipToBounds()) { constraints ->
            val loose = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
            val content = subcompose("body") {
                Markdown(parsed, colors = markdownColors, typography = typography, components = components, modifier = Modifier.fillMaxWidth())
            }.map { it.measure(loose) }
            val full = content.maxOfOrNull { it.height } ?: 0
            val cap = CollapsedBodyHeight.roundToPx()
            val overflowing = full > cap
            val shown = if (overflowing && !expanded) cap else full
            val toggle = if (!overflowing) emptyList() else subcompose("toggle") {
                Text(
                    stringResource(if (expanded) Res.string.waits_show_less else Res.string.waits_show_more),
                    color = colors.accentText, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 4.dp, bottom = 2.dp).clickable(role = Role.Button) { expanded = !expanded }.testTag("wait-body-toggle-$id"),
                )
            }.map { it.measure(loose) }
            val height = shown + (toggle.maxOfOrNull { it.height } ?: 0)
            layout(constraints.maxWidth, height) {
                content.forEach { it.placeRelative(0, 0) }
                toggle.forEach { it.placeRelative(0, shown) }
            }
        }
    }
}
