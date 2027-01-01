package com.openminis.app.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

/**
 * [YF-lift-sheet] Bottom sheet with a fixed 250 ms slide-up / slide-down.
 *
 * The Material3 [androidx.compose.material3.ModalBottomSheet] drives its
 * enter/exit animation from the theme's motion scheme (springs), which cannot
 * be overridden from app code — `SheetState.showMotionSpec` is internal to the
 * material3 module. The model pickers need an explicit, predictable lift/drop
 * speed (250 ms baseline in both directions), so this sheet owns the animation
 * itself: a full-screen dialog with a scrim and a bottom-anchored panel whose
 * translationY is animated with `tween(LIFT_SHEET_DURATION_MS)`.
 *
 * Closing goes through [close] (passed to the content): it slides the panel
 * down over the same 250 ms and only then runs the caller's action, so
 * "完成" / drag-to-close / back all end with the same visible motion.
 */
const val LIFT_SHEET_DURATION_MS: Int = 250

@Composable
fun LiftSheet(
    onDismiss: () -> Unit,
    interceptDismiss: () -> Boolean = { false },
    heightFraction: Float = 0.9f,
    content: @Composable ColumnScope.(close: (() -> Unit) -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(0f) }
    var panelHeightPx by remember { mutableStateOf(0) }
    var closing by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }

    val close: (() -> Unit) -> Unit = { action ->
        if (!closing) {
            closing = true
            scope.launch {
                progress.animateTo(0f, tween(LIFT_SHEET_DURATION_MS))
                action()
            }
        }
    }

    val requestDismiss: () -> Unit = {
        if (!closing && !interceptDismiss()) close(onDismiss)
    }
    Dialog(
        onDismissRequest = requestDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(Modifier.fillMaxSize()) {
            // Scrim: fades with the panel (0 → ~32% black).
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = progress.value * 0.32f }
                    .background(Color.Black)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = requestDismiss,
                    ),
            )
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .fillMaxHeight(heightFraction.coerceIn(0.1f, 1f))
                    .onSizeChanged { size ->
                        panelHeightPx = size.height
                        if (!started && size.height > 0) {
                            started = true
                            scope.launch {
                                progress.snapTo(0f)
                                progress.animateTo(1f, tween(LIFT_SHEET_DURATION_MS))
                            }
                        }
                    }
                    .graphicsLayer {
                        alpha = progress.value
                        translationY = (1f - progress.value) * panelHeightPx
                    }
                    .imePadding()
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { },
            ) {
                // [YF-picker-contrast] A Dialog has no Surface above it, so
                // LocalContentColor would default to black: dark text on the
                // dark sheet. Provide the theme's foreground so every picker
                // reads white in dark mode and black in light mode.
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                    content(close)
                }
            }
        }
    }
}
