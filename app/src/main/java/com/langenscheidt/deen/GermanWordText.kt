package com.langenscheidt.deen

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import com.langenscheidt.deen.model.GermanText
import com.langenscheidt.deen.model.wordSpans

/** Renders German prose with every word tappable. Rule 1: nothing else should render [GermanText]. */
@Composable
fun GermanWordText(
    text: GermanText,
    onWord: (String) -> Unit,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
) {
    val currentOnWord by rememberUpdatedState(onWord)
    val annotated = remember(text) { tappableWords(text) { currentOnWord(it) } }
    Text(annotated, modifier, style = style)
}

/** The same for a paragraph whose parts look different. */
@Composable
fun GermanWordText(
    line: EntryLine,
    onWord: (String) -> Unit,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    styleOf: (Role) -> SpanStyle,
) {
    val currentOnWord by rememberUpdatedState(onWord)
    val roleStyles = Role.entries.map(styleOf)
    val annotated = remember(line, roleStyles) {
        AnnotatedString.Builder(tappableWords(GermanText(line.text)) { currentOnWord(it) }).apply {
            for ((range, role) in line.roles) addStyle(roleStyles[role.ordinal], range.first, range.last + 1)
        }.toAnnotatedString()
    }
    Text(annotated, modifier, style = style)
}

fun tappableWords(text: GermanText, onWord: (String) -> Unit): AnnotatedString {
    val raw = text.raw
    return AnnotatedString.Builder(raw).apply {
        for (span in wordSpans(raw)) {
            val word = raw.substring(span)
            addLink(LinkAnnotation.Clickable("word", PLAIN) { onWord(word) }, span.first, span.last + 1)
        }
    }.toAnnotatedString()
}

/** [shown] as a single tap target that looks up [word]. */
fun tappableAs(shown: String, word: String, onWord: (String) -> Unit): AnnotatedString =
    AnnotatedString.Builder(shown).apply {
        addLink(LinkAnnotation.Clickable("word", PLAIN) { onWord(word) }, 0, shown.length)
    }.toAnnotatedString()

/** Without this Material underlines every link, and here every word is one. */
private val PLAIN = TextLinkStyles(SpanStyle())
