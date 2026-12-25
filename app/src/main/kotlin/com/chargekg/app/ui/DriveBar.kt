package com.chargekg.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import com.chargekg.app.data.Station
import com.chargekg.app.domain.Battery
import com.chargekg.app.domain.ROAD_FACTOR
import com.chargekg.app.domain.arrival
import com.chargekg.app.util.formatDistance
import com.chargekg.app.util.formatDuration

/** Полоса поездки: сколько осталось, крупно — читают её за рулём. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DriveBar(drive: Drive, battery: Battery?, onStop: () -> Unit, modifier: Modifier = Modifier) {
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
        modifier = modifier.fillMaxWidth(),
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
                if (drive.station != null) {
                    val roadM = if (drive.route != null) drive.leftM.toDouble() else drive.leftM * ROAD_FACTOR
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Availability(drive.station)
                        battery?.let { ArrivalLine(it.arrival(roadM)) }
                    }
                }
            }
            IconButton(onClick = onStop) {
                Icon(AppIcons.Close, contentDescription = stringResource(R.string.drive_stop))
            }
        }
    }
}

/** Ждут ли там свободные порты: об этом лучше узнать в пути, а не на месте. */
@Composable
private fun Availability(station: Station) {
    val free = station.free
    Text(
        when {
            free == null -> stringResource(R.string.station_unknown_busy)
            free > 0 -> stringResource(R.string.drive_free, free, station.total)
            else -> stringResource(R.string.drive_no_free)
        },
        style = MaterialTheme.typography.bodyMedium,
        color = when {
            free == null -> MaterialTheme.colorScheme.onSurfaceVariant
            free > 0 -> StatusColors.free
            else -> StatusColors.busy
        },
    )
}
