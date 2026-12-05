package io.github.ttbox.kodifin.ui.remote

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.ttbox.kodifin.model.Chapter
import io.github.ttbox.kodifin.model.formatHms
import androidx.compose.ui.res.stringResource
import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.ui.text.asString

/** Index du chapitre contenant [positionMs] (dernier chapitre commencé), ou `null`. */
internal fun chapterAt(chapters: List<Chapter>, positionMs: Long): Int? =
    chapters.indexOfLast { it.startMs <= positionMs }.takeIf { it >= 0 }

/**
 * Part de largeur de chaque chapitre dans la bande (somme 1) : proportionnelle à sa durée, mais
 * au moins [minFraction] pour rester touchable (un chapitre de quelques secondes ne devient pas
 * une ligne de 1 px). Les chapitres longs cèdent la place prise par les courts. Trop de chapitres
 * pour garantir ce minimum : largeurs égales.
 */
internal fun chapterWeights(chapters: List<Chapter>, durationMs: Long, minFraction: Float): List<Float> {
    if (chapters.isEmpty()) return emptyList()
    val lengths = chapters.mapIndexed { i, c ->
        ((chapters.getOrNull(i + 1)?.startMs ?: durationMs) - c.startMs).coerceAtLeast(1).toDouble()
    }
    val n = chapters.size
    val min = minFraction.toDouble().coerceIn(0.0, 1.0 / n)
    // Répartition par paliers : un chapitre trop court est fixé au minimum, le reste est
    // redistribué proportionnellement aux autres, jusqu'à stabilité.
    val fixed = BooleanArray(n)
    var weights = DoubleArray(n)
    repeat(n + 1) {
        val free = 1.0 - min * fixed.count { it }
        val freeLength = lengths.indices.filterNot { fixed[it] }.sumOf { lengths[it] }
        weights = DoubleArray(n) { i -> if (fixed[i]) min else if (freeLength > 0) free * lengths[i] / freeLength else 0.0 }
        val tooSmall = weights.indices.filter { !fixed[it] && weights[it] < min }
        if (tooSmall.isEmpty()) return weights.map { it.toFloat() }
        tooSmall.forEach { fixed[it] = true }
    }
    return weights.map { it.toFloat() }
}

/** Libellé d'un chapitre : « Chapitre 3/12 · Nom » (nom omis s'il est absent). */
internal fun chapterLabel(chapters: List<Chapter>, index: Int): UiText {
    val name = chapters[index].name
    return if (name != null) {
        UiText.Res(R.string.remote_chapter_named, index + 1, chapters.size, name)
    } else {
        UiText.Res(R.string.remote_chapter, index + 1, chapters.size)
    }
}

/**
 * Barre d'avancement pleine largeur : curseur précis (le temps visé s'affiche pendant le
 * glissement), repères de chapitres sur la piste et bande de chapitres cliquables en dessous
 * (un appui place la lecture au début du chapitre).
 */
@Composable
fun MediaProgress(
    positionMs: Long,
    durationMs: Long,
    chapters: List<Chapter>,
    canSeek: Boolean,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (durationMs <= 0) return
    val slider = remember { RemoteSliderState(tolerance = SEEK_TOLERANCE_MS) }
    val remote = positionMs.toFloat()
    LaunchedEffect(remote) { slider.onRemoteValue(remote) }
    PendingExpiry(slider)
    val duration = durationMs.toFloat()
    val shown = slider.displayed(remote).coerceIn(0f, duration)
    val dragging = slider.dragValue != null
    val marks = chapters.filter { it.startMs in 1 until durationMs }
    val current = chapterAt(chapters, shown.toLong())
    val haptic = LocalHapticFeedback.current
    val positionLabel = stringResource(R.string.remote_progress_position)

    fun seek(ms: Long) {
        slider.onDrag(ms.toFloat())
        slider.onDragFinished()?.let { onSeek(it.toLong()) }
    }

    Column(modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth()) {
            Slider(
                value = shown,
                onValueChange = slider::onDrag,
                onValueChangeFinished = { slider.onDragFinished()?.let { onSeek(it.toLong()) } },
                valueRange = 0f..duration,
                enabled = canSeek,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = positionLabel },
            )
            if (marks.isNotEmpty()) {
                // Repères de début de chapitre, dessinés sur la piste du curseur.
                val color = MaterialTheme.colorScheme.onSurface
                Canvas(Modifier.matchParentSize()) {
                    val y = size.height / 2
                    marks.forEach { c ->
                        val x = size.width * (c.startMs / duration)
                        drawLine(color, Offset(x, y - 9.dp.toPx()), Offset(x, y + 9.dp.toPx()), strokeWidth = 2.dp.toPx())
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                formatHms(shown.toLong()),
                style = if (dragging) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelMedium,
                fontWeight = if (dragging) FontWeight.Bold else null,
            )
            Text(
                current?.let { chapterLabel(chapters, it).asString() }.orEmpty(),
                style = MaterialTheme.typography.labelMedium,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            )
            val remaining = formatHms(durationMs - shown.toLong())
            val remainingLabel = stringResource(R.string.remote_progress_remaining, remaining)
            Text(
                "−$remaining",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.semantics { contentDescription = remainingLabel },
            )
        }
        if (chapters.size > 1) {
            // Bande de chapitres : largeur proportionnelle à la durée (avec une largeur minimale
            // touchable), chapitre courant en évidence.
            BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                val weights = remember(chapters, durationMs, maxWidth) {
                    chapterWeights(chapters, durationMs, if (maxWidth > 0.dp) CHAPTER_MIN_WIDTH / maxWidth else 0f)
                }
                Row(
                    Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(8.dp)),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    chapters.forEachIndexed { i, c ->
                        val weight = weights[i]
                        val selected = i == current
                        val label = chapterLabel(chapters, i).asString()
                        val goTo = stringResource(R.string.remote_chapter_go_to, label)
                        val description = stringResource(R.string.remote_chapter_at, label, formatHms(c.startMs))
                        Surface(
                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .weight(weight)
                                .fillMaxHeight()
                                .clickable(enabled = canSeek, onClickLabel = goTo) {
                                    haptic.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                    seek(c.startMs)
                                }
                                .semantics { contentDescription = description },
                        ) {
                            if (weight > 0.06f) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    c.name ?: "${i + 1}",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Largeur minimale d'un chapitre dans la bande : assez pour le toucher du doigt. */
private val CHAPTER_MIN_WIDTH = 16.dp

/**
 * Carte « avancement » pleine largeur (tablettes et téléphone couché) : titre compact sur une
 * ligne puis [MediaProgress].
 */
@Composable
fun ProgressCard(
    title: String?,
    status: String?,
    positionMs: Long,
    durationMs: Long,
    chapters: List<Chapter>,
    canSeek: Boolean,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
    /** Épisode : « S01E10 · Titre de l'épisode » (le titre est alors le nom de la série). */
    subtitle: String? = null,
) {
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
                    Text(
                        title ?: stringResource(R.string.remote_nothing_playing),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (subtitle != null) {
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false).padding(start = 12.dp),
                        )
                    }
                }
                if (status != null) Text(status, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 12.dp))
            }
            MediaProgress(positionMs, durationMs, chapters, canSeek, onSeek)
        }
    }
}
