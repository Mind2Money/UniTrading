package com.unitrading.ui

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned

/** Only compare bounds within the same window. Offsets never change a user's saved position. */
internal data class TicketBounds(val root: Any, val rect: Rect)
internal val LocalTicketObstacles = staticCompositionLocalOf<MutableMap<Any, TicketBounds>?> { null }

@Composable
internal fun Modifier.reportTicketBounds(): Modifier {
    val bounds = LocalTicketObstacles.current ?: return this
    val id = remember { Any() }
    DisposableEffect(bounds, id) { onDispose { bounds.remove(id) } }
    return onGloballyPositioned { bounds[id] = TicketBounds(it.findRootCoordinates(), it.boundsInRoot()) }
}

internal fun clearTicket(origin: Offset, width: Float, height: Float, maxX: Float, maxY: Float,
                         obstacles: List<Rect>, gap: Float): Offset {
    fun clear(pos: Offset) = obstacles.none { Rect(pos.x, pos.y, pos.x + width, pos.y + height).overlaps(it) }
    if (clear(origin)) return origin
    return obstacles.flatMap { box ->
        listOf(Offset(box.left - width - gap, origin.y), Offset(box.right + gap, origin.y),
            Offset(origin.x, box.top - height - gap), Offset(origin.x, box.bottom + gap))
    }.filter { it.x in 0f..maxX && it.y in 0f..maxY && clear(it) }
        .minByOrNull { (it - origin).getDistanceSquared() } ?: origin
}
