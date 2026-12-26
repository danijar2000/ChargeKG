package com.chargekg.app.ui

import android.location.Location
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.chargekg.app.R
import com.chargekg.app.car.CarState
import com.chargekg.app.data.Station
import com.chargekg.app.domain.Arrival
import com.chargekg.app.domain.Battery
import com.chargekg.app.domain.LatLng
import com.chargekg.app.domain.ROAD_FACTOR
import com.chargekg.app.domain.Reach
import com.chargekg.app.domain.arrival
import com.chargekg.app.domain.metersBetween
import kotlin.math.roundToInt

object ChargeColors {
    val ok = StatusColors.free
    val low = Color(0xFFD97706)
    val bad = StatusColors.busy

    fun ofLevel(percent: Double?): Color = when {
        percent == null || percent > 20 -> ok
        percent > 10 -> low
        else -> bad
    }
}

fun reachColor(reach: Reach): Color = when (reach) {
    Reach.OK -> ChargeColors.ok
    Reach.LOW -> ChargeColors.low
    Reach.RISK, Reach.NO -> ChargeColors.bad
}

/** Остаток у станции: по дороге, если её длина известна, иначе по прямой с запасом. */
fun Battery.arrivalAt(station: Station, here: Location?): Arrival? {
    station.roadM?.let { return arrival(it.toDouble()) }
    if (here == null) return null
    return arrivalAt(LatLng(station.lat, station.lng), LatLng(here.latitude, here.longitude))
}

fun Battery.arrivalAt(to: LatLng, from: LatLng): Arrival = arrival(metersBetween(from, to) * ROAD_FACTOR)

/** Батарейка: заливка — заряд. null — заряд неизвестен. */
@Composable
fun BatteryGlyph(percent: Double?, color: Color, width: Dp, modifier: Modifier = Modifier) {
    val outline = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(modifier.size(width, width * 0.5f)) {
        val line = size.height * 0.1f
        val tip = size.width * 0.07f
        val body = Size(size.width - tip - line, size.height - line)
        drawRoundRect(
            outline, Offset(line / 2, line / 2), body,
            CornerRadius(size.height * 0.28f), Stroke(line),
        )
        drawRoundRect(
            outline, Offset(size.width - tip * 0.8f, size.height * 0.33f),
            Size(tip * 0.8f, size.height * 0.34f), CornerRadius(tip * 0.4f),
        )
        if (percent != null) {
            val gap = line * 2f
            val room = body.width + line - gap * 2
            drawRoundRect(
                color, Offset(gap, gap),
                // Совсем тонкая полоска не видна, а пустая батарея — это ноль.
                Size((room * percent.toFloat() / 100).coerceIn(size.height * 0.12f, room), size.height - gap * 2),
                CornerRadius(size.height * 0.14f),
            )
        }
    }
}

/** Заряд на карте: процент и на сколько хватит. Нажатие открывает машину. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChargePill(car: CarState, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val battery = car.battery
    val label = stringResource(R.string.car_title)
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.semantics { contentDescription = label },
    ) {
        Row(
            Modifier.heightIn(min = 40.dp).padding(horizontal = 14.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BatteryGlyph(battery?.percent, ChargeColors.ofLevel(battery?.percent), 28.dp)
            if (battery == null) {
                Text(stringResource(R.string.car_pill_empty), style = MaterialTheme.typography.labelLarge, maxLines = 1)
            } else {
                // Километры — рядом с процентом, а на узком экране под ним.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.percent, battery.percent.roundToInt()),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    // Число с приборки — как есть, свой расчёт — со знаком «примерно».
                    Text(
                        car.dashKm?.let { stringResource(R.string.car_range_short, it) }
                            ?: stringResource(R.string.car_range_about, battery.rangeKm),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
fun arrivalText(arrival: Arrival): String = when (arrival.reach) {
    Reach.OK -> stringResource(R.string.reach_ok, arrival.percent)
    Reach.LOW -> stringResource(R.string.reach_low, arrival.percent)
    Reach.RISK -> stringResource(R.string.reach_risk)
    Reach.NO -> stringResource(R.string.reach_no, arrival.shortKm)
}

/** Хватит ли заряда до станции — одной строкой, одинаково во всём приложении. */
@Composable
fun ArrivalLine(arrival: Arrival, modifier: Modifier = Modifier) {
    val color = reachColor(arrival.reach)
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BatteryGlyph(arrival.percent.toDouble(), color, 22.dp)
        Text(
            arrivalText(arrival),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (arrival.reach == Reach.OK) FontWeight.Normal else FontWeight.SemiBold,
            color = if (arrival.reach == Reach.OK) MaterialTheme.colorScheme.onSurface else color,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
