package com.chargekg.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.chargekg.app.R
import com.chargekg.app.util.formatDistance
import com.chargekg.app.util.formatDuration

/** Полоса поездки: сколько осталось, крупно — читают её за рулём. */
@Composable
fun DriveBar(drive: Drive, onStop: () -> Unit) {
    val context = LocalContext.current
    val title = when {
        drive.station == null -> stringResource(R.string.drive_title)
        drive.route != null ->
            "${formatDuration(context, drive.leftS)} · ${formatDistance(context, drive.leftM)}"
        else -> stringResource(R.string.dist_straight, formatDistance(context, drive.leftM))
    }
    Surface(
        shape = MaterialTheme.shapes.large,
        shadowElevation = 6.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(
                Modifier
                    .weight(1f)
                    .padding(start = 16.dp, top = 12.dp, bottom = 12.dp),
            ) {
                Text(title, style = MaterialTheme.typography.headlineSmall)
                Text(
                    when {
                        drive.station == null -> stringResource(R.string.drive_hint)
                        drive.auto -> stringResource(R.string.drive_nearest, drive.station.name)
                        else -> drive.station.name
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onStop) {
                Icon(AppIcons.Close, contentDescription = stringResource(R.string.drive_stop))
            }
        }
    }
}
