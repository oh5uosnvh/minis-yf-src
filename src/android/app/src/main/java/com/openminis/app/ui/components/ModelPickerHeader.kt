package com.openminis.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openminis.app.R

/**
 * [YF-lift-sheet] Shared header for the picker sheets.
 *
 * Title centred, "完成" on the right, an optional [leading] slot on the left
 * (the model-list sheet puts 全选 / 清空 there). Closing goes through [close],
 * which runs the sheet's 250 ms slide-down and only then the caller's action;
 * the drag handle area above the row also closes on a downward drag > 56dp.
 */
@Composable
internal fun ModelPickerHeader(
    title: String,
    close: (() -> Unit) -> Unit,
    onDismiss: () -> Unit,
    leading: (@Composable () -> Unit)? = null,
    doneEnabled: Boolean = true,
    requestDismiss: (() -> Unit)? = null,
    onDone: () -> Unit = onDismiss,
) {
    var closing by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().pointerInput(close) {
            val threshold = 56.dp.toPx()
            var distance = 0f
            detectVerticalDragGestures(
                onDragStart = { distance = 0f },
                onVerticalDrag = { change, dy ->
                    change.consume()
                    distance += dy
                    if (distance > threshold && !closing) {
                        distance = Float.NEGATIVE_INFINITY
                        if (requestDismiss != null) requestDismiss() else close(onDismiss)
                    }
                },
            )
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.padding(top = 6.dp, bottom = 4.dp).size(32.dp, 4.dp)
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f), RoundedCornerShape(2.dp)))
        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
            if (leading != null) {
                Box(Modifier.align(Alignment.CenterStart)) { leading() }
            }
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                // [YF-picker-contrast] Explicit theme foreground: the Dialog
                // window can fall back to the platform light theme, which left
                // dark text on the dark sheet (invisible in dark mode).
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.align(Alignment.Center),
            )
            Box(Modifier.align(Alignment.CenterEnd)) {
                MinisTextButton(onClick = { if (!closing) { closing = true; close(onDone) } }, enabled = doneEnabled && !closing) {
                    Text(stringResource(R.string.model_picker_done))
                }
            }
        }
    }
}
