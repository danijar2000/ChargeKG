package com.chargekg.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.chargekg.app.R
import com.chargekg.app.car.CarLink
import com.chargekg.app.car.CarState
import com.chargekg.app.domain.Battery
import kotlin.math.roundToInt

/**
 * Машина: заряд, запас хода и откуда они взяты. В самой BYD числа приходят от
 * машины; на телефоне их двигают пальцем.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CarSheet(
    car: CarState,
    onManual: (percent: Double, capacity: Double, per100: Double) -> Unit,
    onConnect: () -> Unit,
    onForget: () -> Unit,
    onDismiss: () -> Unit,
) {
    var percent by rememberSaveable { mutableFloatStateOf(car.percent?.toFloat() ?: 50f) }
    var capacity by rememberSaveable { mutableFloatStateOf(car.capacityKwh.toFloat()) }
    var per100 by rememberSaveable { mutableFloatStateOf(car.per100.toFloat()) }
    // Пока ползунки не тронули, показывать придуманные пятьдесят нельзя.
    var touched by rememberSaveable { mutableStateOf(car.percent != null) }

    fun save() {
        touched = true
        onManual(percent.toDouble(), capacity.toDouble(), per100.toDouble())
    }

    val shown = when {
        car.live -> car.battery
        touched -> Battery(percent.toDouble(), capacity.toDouble(), per100.toDouble())
        else -> null
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp),
        ) {
            // В машине спрашивать нечего: сначала предлагаем подключиться.
            if (shown != null || !car.inCar) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    BatteryGlyph(shown?.percent, ChargeColors.ofLevel(shown?.percent), 72.dp)
                    Column {
                        Text(
                            shown?.let { stringResource(R.string.percent, it.percent.roundToInt()) }
                                ?: stringResource(R.string.car_ask),
                            style = if (shown != null) MaterialTheme.typography.displaySmall
                            else MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (shown != null) {
                            Text(
                                stringResource(R.string.car_range, shown.rangeKm),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }

            if (car.live) {
                Text(stringResource(R.string.car_live), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                Fact(R.string.car_capacity, stringResource(R.string.car_kwh, car.capacityKwh.roundToInt()))
                Fact(R.string.car_per_100, stringResource(R.string.car_kwh, car.per100.roundToInt()))
            } else {
                if (car.inCar) {
                    Connect(car.link, onConnect)
                    Spacer(Modifier.height(16.dp))
                }
                Knob(
                    R.string.car_charge, stringResource(R.string.percent, percent.roundToInt()),
                    percent, 1f..100f, { percent = it; touched = true }, ::save,
                )
                Knob(
                    R.string.car_capacity, stringResource(R.string.car_kwh, capacity.roundToInt()),
                    capacity, 15f..150f, { capacity = it }, ::save,
                )
                Knob(
                    R.string.car_per_100, stringResource(R.string.car_kwh, per100.roundToInt()),
                    per100, 10f..35f, { per100 = it }, ::save,
                )
                Text(
                    stringResource(R.string.car_manual_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = {
                        save()
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) { Text(stringResource(R.string.btn_done)) }
            }

            if (car.percent != null) {
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.car_map_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onForget, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                    Text(stringResource(if (car.live) R.string.car_disconnect else R.string.car_forget))
                }
            }
        }
    }
}

@Composable
private fun Connect(link: CarLink, onConnect: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.car_connect_title), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(
                    when (link) {
                        CarLink.OFF -> R.string.car_link_off
                        CarLink.DENIED -> R.string.car_link_denied
                        CarLink.NO_DATA -> R.string.car_link_no_data
                        CarLink.ASKING -> R.string.car_link_asking
                        CarLink.NONE, CarLink.LIVE -> R.string.car_connect_hint
                    }
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = onConnect, enabled = link != CarLink.ASKING, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.car_connect))
            }
        }
    }
}

@Composable
private fun Fact(title: Int, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(stringResource(title), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun Knob(
    title: Int,
    value: String,
    at: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    onDone: () -> Unit,
) {
    val label = stringResource(title)
    Fact(title, value)
    Slider(
        value = at.coerceIn(range),
        onValueChange = { onChange(it.roundToInt().toFloat()) },
        onValueChangeFinished = onDone,
        valueRange = range,
        modifier = Modifier.semantics { contentDescription = label },
    )
}
