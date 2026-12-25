package com.chargekg.app.car

import android.content.Context
import android.util.Log
import com.chargekg.app.domain.Battery
import com.chargekg.app.domain.Odometer
import com.chargekg.app.domain.SANE_CAPACITY
import com.chargekg.app.domain.averagePer100
import com.chargekg.app.domain.plusReading
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

enum class CarLink {
    /** Не подключали. */
    NONE,

    /** На экране системный вопрос о доступе. */
    ASKING,
    LIVE,

    /** В машине выключена отладка. */
    OFF,
    DENIED,

    /** Связь есть, а заряд эта модель по известным адресам не отдаёт. */
    NO_DATA,
}

data class CarState(
    /** Приложение запущено на экране машины. */
    val inCar: Boolean = false,
    val link: CarLink = CarLink.NONE,
    val capacityKwh: Double = DEFAULT_CAPACITY,
    val per100: Double = DEFAULT_PER_100,
    /** null — неизвестен или устарел. */
    val percent: Double? = null,
) {
    val battery: Battery? get() = percent?.let { Battery(it, capacityKwh, per100) }
    val live: Boolean get() = link == CarLink.LIVE
}

const val DEFAULT_CAPACITY = 60.0
const val DEFAULT_PER_100 = 18.0

/** Указанному вручную заряду верим столько: за ночь машину могли зарядить. */
private const val MANUAL_TTL_MS = 12 * 3_600_000L

/** Ответа машины хватает на столько — дальше он уже прошлое. */
private const val LIVE_TTL_MS = 120_000L

/**
 * Заряд машины. В самой машине он приходит от неё; на телефоне его указывает
 * человек, а дальше заряд убывает по мере езды. На сервер ничего не уходит.
 */
class CarStore(
    context: Context,
    inCar: Boolean = BydCar.isHere,
    private val clock: () -> Long = System::currentTimeMillis,
    private val open: () -> BydCar = { BydCar(AdbShell(KeystoreAdbKey())) },
) {
    private val prefs = context.applicationContext.getSharedPreferences("car", Context.MODE_PRIVATE)
    private val reading = Mutex()
    private var car: BydCar? = null
    private var liveAt = 0L
    private var window = loadWindow()

    private val _state = MutableStateFlow(
        CarState(
            inCar = inCar,
            capacityKwh = prefs.getFloat(KEY_CAPACITY, DEFAULT_CAPACITY.toFloat()).toDouble(),
            per100 = prefs.getFloat(KEY_PER_100, DEFAULT_PER_100.toFloat()).toDouble(),
            percent = manualPercent(),
        )
    )
    val state: StateFlow<CarState> = _state.asStateFlow()

    private fun manualPercent(): Double? {
        val age = clock() - prefs.getLong(KEY_AT, 0L)
        return if (age in 0..MANUAL_TTL_MS && prefs.contains(KEY_PERCENT)) {
            prefs.getFloat(KEY_PERCENT, 0f).toDouble()
        } else null
    }

    fun setManual(percent: Double, capacityKwh: Double, per100: Double) {
        prefs.edit()
            .putFloat(KEY_PERCENT, percent.toFloat())
            .putFloat(KEY_CAPACITY, capacityKwh.toFloat())
            .putFloat(KEY_PER_100, per100.toFloat())
            .putLong(KEY_AT, clock())
            .apply()
        _state.update { it.copy(percent = percent, capacityKwh = capacityKwh, per100 = per100) }
    }

    /** Больше не показывать заряд; машину, если она подключена, отключить. */
    suspend fun forget() = reading.withLock {
        prefs.edit().remove(KEY_PERCENT).remove(KEY_AT).putBoolean(KEY_LINKED, false).apply()
        disconnect()
        _state.update { it.copy(percent = null, link = CarLink.NONE) }
    }

    /** Проехали ещё немного: указанный вручную заряд убывает сам. */
    fun travelled(meters: Double) {
        val now = _state.value
        val battery = now.battery ?: return
        if (now.live) return
        val left = (battery.percent - meters / 1000 * battery.per100 / battery.capacityKwh).coerceAtLeast(0.0)
        prefs.edit().putFloat(KEY_PERCENT, left.toFloat()).apply()
        _state.update { it.copy(percent = left) }
    }

    /** Постояли у станции — скорее всего зарядились, и прежнее число неверно. */
    fun charged() {
        if (_state.value.live) return
        prefs.edit().remove(KEY_PERCENT).apply()
        _state.update { it.copy(percent = null) }
    }

    /** Подключали ли машину раньше: тогда спрашиваем её без напоминаний. */
    val linked: Boolean get() = _state.value.inCar && prefs.getBoolean(KEY_LINKED, false)

    /** Человек нажал «Подключить»: система спросит его о доступе. */
    suspend fun connect() {
        _state.update { it.copy(link = CarLink.ASKING) }
        poll(ask = true)
        if (_state.value.live) prefs.edit().putBoolean(KEY_LINKED, true).apply()
    }

    suspend fun poll(ask: Boolean = false) = reading.withLock {
        val link = withContext(Dispatchers.IO) {
            try {
                val source = car ?: open().also { car = it }
                val answer = source.read(ask)
                if (answer == null) CarLink.NO_DATA else {
                    accept(answer)
                    CarLink.LIVE
                }
            } catch (e: AdbOffException) {
                CarLink.OFF
            } catch (e: AdbDeniedException) {
                CarLink.DENIED
            } catch (e: IOException) {
                Log.w(TAG, "машина не ответила", e)
                CarLink.NO_DATA
            } catch (e: java.security.GeneralSecurityException) {
                Log.w(TAG, "ключ недоступен", e)
                CarLink.NO_DATA
            } catch (e: java.security.ProviderException) {
                // Так хранилище ключей сообщает о поломках в прошивке.
                Log.w(TAG, "хранилище ключей не работает", e)
                CarLink.NO_DATA
            }
        }
        if (link == CarLink.LIVE) return@withLock
        // Один пропущенный ответ в дороге — не повод убирать заряд с экрана.
        if (_state.value.live && clock() - liveAt < LIVE_TTL_MS) return@withLock
        _state.update { it.copy(link = link, percent = if (it.live) null else it.percent) }
    }

    private fun accept(r: CarReading) {
        liveAt = clock()
        val capacity = r.remainKwh
            // На малом заряде деление усиливает ошибку округления.
            ?.takeIf { r.percent >= 20 }
            ?.let { it / r.percent * 100 }
            ?.takeIf { it in SANE_CAPACITY }
        val per100 = r.odometer?.let { now ->
            val next = window.plusReading(now)
            if (next !== window) {
                window = next
                prefs.edit().putString(KEY_WINDOW, next.joinToString(";") { "${it.km},${it.kwh}" }).apply()
            }
            averagePer100(next, now)
        }
        _state.update {
            it.copy(
                link = CarLink.LIVE,
                percent = r.percent,
                capacityKwh = capacity ?: it.capacityKwh,
                per100 = per100 ?: it.per100,
            )
        }
    }

    /** Приложение ушло с экрана — соединение держать незачем. */
    suspend fun pause() = reading.withLock { disconnect() }

    private suspend fun disconnect() = withContext(Dispatchers.IO) {
        car?.close()
        car = null
    }

    private fun loadWindow(): List<Odometer> = runCatching {
        prefs.getString(KEY_WINDOW, null).orEmpty().split(';').filter { it.isNotEmpty() }.map {
            val (km, kwh) = it.split(',')
            Odometer(km.toDouble(), kwh.toDouble())
        }
    }.getOrDefault(emptyList())

    private companion object {
        const val TAG = "CarStore"
        const val KEY_PERCENT = "percent"
        const val KEY_AT = "percent_at"
        const val KEY_CAPACITY = "capacity"
        const val KEY_PER_100 = "per100"
        const val KEY_LINKED = "linked"
        const val KEY_WINDOW = "window"
    }
}
