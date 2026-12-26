package com.chargekg.app.car

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import com.chargekg.app.domain.LatLng
import java.math.BigInteger
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
class CarTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val key = PlainKey()
    private var fake: FakeCar? = null
    private var now = 1_000_000_000L
    private var keysDeleted = 0
    private var tables = listOf(CarTable.NEW)

    private fun parse(text: String) = BydCar.parse(text.split("Result:").drop(1))

    @Before
    fun clean() {
        context.getSharedPreferences("car", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun stop() {
        fake?.stop()
    }

    private fun car(trusted: Boolean, allow: Boolean = true) =
        FakeCar(key, trusted, allow).also {
            fake = it
            it.reply = FakeCar.answer(64f, 38.4f, 1_800f, 100_000)
        }

    private fun store(port: Int, inCar: Boolean = true) =
        CarStore(context, inCar, { now }, { now }, wakeMs = 1, deleteKey = { keysDeleted++ }) { BydCar(AdbShell(key, port, replyMs = 2_000, askMs = 2_000), tables) }

    @Test
    fun `машина спрашивает доступ один раз и отдаёт заряд и расход`() = runBlocking {
        val car = car(trusted = false)
        val store = store(car.port)
        store.connect()
        val state = store.state.value
        assertEquals(CarLink.LIVE, state.link)
        assertEquals(64.0, state.percent!!, 0.001)
        assertEquals(60.0, state.capacityKwh, 0.01)
        assertEquals(18.0, state.per100, 0.01)
        assertTrue(store.state.value.auto)
        assertFalse(state.guessed)

        store.pause()
        store.poll()
        assertEquals(1, car.asked)
    }

    @Test
    fun `машине уходят только команды чтения`() = runBlocking {
        val car = car(trusted = true)
        store(car.port).poll()
        val parts = car.commands.single().removePrefix("shell:").split("; ")
        assertEquals(5, parts.size)
        assertTrue(parts.all { Regex("service call autoservice [57] i32 \\d+ i32 -?\\d+").matches(it) })
    }

    @Test
    fun `без нажатия человека доступ не спрашивается`() = runBlocking {
        val car = car(trusted = false)
        val store = store(car.port)
        store.poll()
        assertEquals(CarLink.DENIED, store.state.value.link)
        assertEquals(0, car.asked)
    }

    @Test
    fun `в машине подключаемся сами, а отключённую не трогаем`() = runBlocking {
        val car = car(trusted = true)
        val store = store(car.port)
        assertTrue(store.state.value.auto)
        assertFalse(store(car.port, inCar = false).state.value.auto)
        store.forget()
        assertFalse(store(car.port).state.value.auto)
        store.connect()
        assertTrue(store(car.port).state.value.auto)
    }

    @Test
    fun `на старой прошивке заряд лежит в другом месте`() = runBlocking {
        val car = car(trusted = true)
        val good = car.reply
        tables = listOf(CarTable.NEW, CarTable.OLD)
        car.reply = FakeCar.line(65535).repeat(5) + good
        val store = store(car.port)
        store.poll()
        assertEquals(64.0, store.state.value.percent!!, 0.001)
        // Дальше спрашиваем только подошедшее место.
        car.reply = good
        store.poll()
        assertEquals(CarLink.LIVE, store.state.value.link)
        assertEquals("shell:" + CarTable.OLD.command, car.commands.last())
    }

    @Test
    fun `места берутся у прошивки по именам`() {
        val names = mapOf(
            "STATISTIC_ELEC_PERCENTAGE" to 1, "STATISTIC_TOTAL_ELEC_CONSUMPTION" to 3, "STATISTIC_TOTAL_MILEAGE" to -4,
        )
        assertEquals(CarTable(1, CarTable.NEW.remain, 3, -4, CarTable.NEW.range), CarTable.named { _, name -> names[name] })
        assertNull(CarTable.named { _, _ -> null })
    }

    @Test
    fun `вместо заряда видно, что ответила машина`() = runBlocking {
        val car = car(trusted = true)
        car.reply = FakeCar.line(65535).repeat(5)
        val store = store(car.port)
        store.poll()
        assertEquals("0000ffff 0000ffff 0000ffff 0000ffff 0000ffff", store.state.value.answer)
        car.reply = "service: Service autoservice does not exist\n"
        store.poll()
        assertEquals("no autoservice", store.state.value.answer)
    }

    @Test
    fun `отказ и выключенная отладка различаются`() = runBlocking {
        val store = store(car(trusted = false, allow = false).port)
        store.connect()
        assertEquals(CarLink.DENIED, store.state.value.link)

        val free = java.net.ServerSocket(0).use { it.localPort }
        val off = store(free)
        off.connect()
        assertEquals(CarLink.OFF, off.state.value.link)
    }

    @Test
    fun `заряд от машины убирается, когда она давно молчит`() = runBlocking {
        val car = car(trusted = true)
        val store = store(car.port)
        store.poll()
        car.reply = FakeCar.line(-10013).repeat(5)
        now += 30_000
        store.poll()
        assertEquals(64.0, store.state.value.percent!!, 0.001)
        now += 120_000
        store.poll()
        assertNull(store.state.value.percent)
        assertEquals(CarLink.NO_DATA, store.state.value.link)
    }

    @Test
    fun `вместо значения машина прислала отказ`() {
        val good = FakeCar.line(64f.toRawBits())
        for (bad in listOf(65535, 1048575, -10013, -10011, (-1f).toRawBits(), Float.NaN.toRawBits(), 0)) {
            assertNull("$bad", parse(FakeCar.line(bad) + good + good + good + good))
        }
        assertNull(parse("Result: Parcel(ffffffff 42800000 '....')\n" + good + good + good + good))
        assertNull(BydCar.parse(List(5) { "" }))
    }

    @Test
    fun `запас хода берётся с приборки, а служебные коды нет`() = runBlocking {
        val car = car(trusted = true)
        val store = store(car.port)
        store.poll()
        assertEquals(355, store.state.value.dashKm)
        for (bad in listOf(0, 2046, 65535, 1048575, -10011)) {
            car.reply = FakeCar.answer(64f, 38.4f, 1_800f, 100_000, range = bad)
            store.poll()
            assertNull("$bad", store.state.value.dashKm)
            assertEquals(64.0, store.state.value.percent!!, 0.001)
        }
        car.reply = ""
        now += 200_000
        store.poll()
        assertNull(store.state.value.dashKm)
    }

    @Test
    fun `пробег бывает в десятых и в целых километрах`() {
        val tenths = parse(FakeCar.answer(50f, 30f, 1_800f, 100_000))!!.odometer!!
        val whole = parse(FakeCar.answer(50f, 30f, 1_800f, 10_000))!!.odometer!!
        assertEquals(10_000.0, tenths.km, 0.01)
        assertEquals(10_000.0, whole.km, 0.01)
    }

    @Test
    fun `отказ по пробегу не прячет заряд`() {
        val good = FakeCar.line(64f.toRawBits())
        for (bad in listOf("Result: Parcel(Error: 0xfffffffffffffffe \"No such file\")\n", "Result: \n")) {
            assertEquals(64.0, parse(good + good + good + bad + good)!!.percent, 0.001)
        }
        val dump = "Result: Parcel(\n  0x00000000: 00000000 42800000 '......B')\n"
        assertEquals(64.0, parse(dump + good + good + good + good)!!.percent, 0.001)
    }

    @Test
    fun `только что включённую машину переспрашивают`() = runBlocking {
        val car = car(trusted = true)
        val good = car.reply
        car.reply = FakeCar.line(0).repeat(5)
        val store = store(car.port)
        store.connect()
        assertEquals(CarLink.NO_DATA, store.state.value.link)
        assertEquals(6, car.commands.size)

        car.reply = good
        store.connect()
        assertEquals(CarLink.LIVE, store.state.value.link)
    }

    @Test
    fun `сбой подписи не оставляет соединение без доступа`() = runBlocking {
        val car = car(trusted = true)
        var broken = true
        val flaky = object : AdbKey by key {
            override fun sign(data: ByteArray): ByteArray {
                if (broken) throw java.security.ProviderException("сбой")
                return key.sign(data)
            }
        }
        val store = CarStore(context, true, { now }, { now }) { BydCar(AdbShell(flaky, car.port, 2_000, 2_000), tables) }
        store.poll()
        assertEquals(CarLink.NO_DATA, store.state.value.link)
        broken = false
        store.poll()
        assertEquals(CarLink.LIVE, store.state.value.link)
    }

    @Test
    fun `отключили машину — ключ удалён, а кнопка была и без связи`() = runBlocking {
        val car = car(trusted = true)
        val store = store(car.port)
        store.connect()
        car.reply = ""
        now += 200_000
        store.poll()
        assertNull(store.state.value.percent)
        assertTrue(store.state.value.auto)
        store.forget()
        assertFalse(store.state.value.auto)
        assertEquals(1, keysDeleted)
        assertFalse(store(car.port).state.value.auto)
    }

    @Test
    fun `после ответа машины старое ручное число не всплывает`() = runBlocking {
        val store = store(car(trusted = true).port)
        store.setManual(20.0, 60.0, 18.0)
        store.poll()
        assertEquals(64.0, store.state.value.percent!!, 0.001)
        assertNull(store(1).state.value.percent)
    }

    /** Точка в [km] километрах к северу от начала пути. */
    private fun CarStore.at(km: Double, speed: Float = 20f) =
        moved(LatLng(42.0 + km / 111.195, 74.6), now, speed, 5f)

    @Test
    fun `указанный вручную заряд убывает в пути и забывается за ночь`() {
        val store = store(1, inCar = false)
        store.at(0.0)
        store.setManual(80.0, 60.0, 18.0)
        for (i in 1..100) {
            now += 30_000
            store.at(i.toDouble())
        }
        assertEquals(50.0, store.state.value.percent!!, 0.1)

        now += 3 * 3_600_000L
        store.expire()
        assertEquals(50.0, store(1, inCar = false).state.value.percent!!, 0.6)
        now += 12 * 3_600_000L
        // И без перезапуска тоже.
        store.expire()
        assertNull(store.state.value.percent)
        val morning = store(1, inCar = false).state.value
        assertNull(morning.percent)
        assertEquals(60.0, morning.capacityKwh, 0.001)
    }

    @Test
    fun `путь с закрытым приложением тоже вычитается`() {
        val store = store(1, inCar = false)
        store.at(0.0)
        store.setManual(80.0, 60.0, 18.0)
        now += 3_600_000
        // 50 км по прямой — это около 65 по дороге.
        store.at(50.0, speed = 0f)
        assertEquals(60.5, store.state.value.percent!!, 0.1)

        now += 3_600_000
        val restarted = store(1, inCar = false)
        restarted.at(100.0, speed = 0f)
        assertEquals(41.0, restarted.state.value.percent!!, 0.1)
        // Старая точка, которую телефон отдаёт первой, не в счёт.
        val again = store(1, inCar = false)
        again.moved(LatLng(42.0, 74.6), now - 600_000, 0f, 5f)
        assertEquals(41.0, again.state.value.percent!!, 0.1)
    }

    @Test
    fun `ёмкость без заряда не выдумывает заряд`() {
        val store = store(1, inCar = false)
        assertTrue(store.state.value.guessed)
        store.setManual(null, 75.0, 18.0)
        assertNull(store.state.value.percent)
        val again = store(1, inCar = false).state.value
        assertNull(again.percent)
        assertEquals(75.0, again.capacityKwh, 0.001)
        assertFalse(again.guessed)
    }

    @Test
    fun `после зарядки прежнее число не показывается и после перезапуска`() {
        val store = store(1, inCar = false)
        store.at(0.0)
        store.setManual(20.0, 60.0, 18.0)
        store.arrived()
        now += 40 * 60_000
        val restarted = store(1, inCar = false)
        restarted.at(0.02, speed = 0f)
        assertNull(restarted.state.value.percent)
        assertNull(store(1, inCar = false).state.value.percent)
    }

    @Test
    fun `проехали станцию мимо — заряд остаётся`() {
        val store = store(1, inCar = false)
        store.at(0.0)
        store.setManual(20.0, 60.0, 18.0)
        store.arrived()
        now += 20_000
        store.at(0.3)
        now += 50_000
        store.at(1.0)
        assertEquals(19.7, store.state.value.percent!!, 0.05)
    }

    @Test
    fun `открытый ключ записан в формате Android`() {
        val raw = Base64.getDecoder().decode(AdbShell.encode(key.public).substringBefore(' '))
        assertEquals(524, raw.size)
        assertEquals(64, raw[0].toInt())
        val modulus = BigInteger(1, raw.copyOfRange(8, 264).reversedArray())
        assertEquals(key.public.modulus, modulus)
        val word = BigInteger.ONE.shiftLeft(32)
        val n0 = BigInteger(1, raw.copyOfRange(4, 8).reversedArray())
        // n0inv · n ≡ −1 (mod 2³²) — определение этого поля.
        assertEquals(word - BigInteger.ONE, (n0 * modulus).mod(word))
        assertArrayEquals(byteArrayOf(1, 0, 1, 0), raw.copyOfRange(520, 524))
    }
}
