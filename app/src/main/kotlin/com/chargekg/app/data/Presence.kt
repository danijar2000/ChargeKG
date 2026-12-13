package com.chargekg.app.data

import android.content.Context
import android.os.Build
import android.util.Log
import com.chargekg.app.BuildConfig
import com.chargekg.app.pb.HelloRequest
import com.chargekg.app.pb.Platform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import com.chargekg.app.pb.Location as PbLocation

data class Place(val lat: Double, val lng: Double, val accuracyM: Float)

/**
 * Сообщает серверу об этой установке: версии приложения и Android и место,
 * если человек дал к нему доступ. По ответу сервер знает, новый ли это
 * пользователь.
 *
 * Идентификатор — случайный UUID, не связанный ни с телефоном, ни с аккаунтом.
 * Он лежит в отдельном файле настроек, который не попадает в резервную копию:
 * иначе два телефона одного человека считались бы одной установкой.
 */
class Presence(context: Context, private val api: ChargeApi) {
    private val prefs = context.applicationContext
        .getSharedPreferences("install", Context.MODE_PRIVATE)
    private val sending = Mutex()

    @Volatile
    private var known = false

    val installId: String by lazy {
        prefs.getString(KEY_ID, null)
            ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_ID, it).apply() }
    }

    /** Ошибка глотается: без связи карта из кэша работает, а это подождёт. */
    suspend fun hello(place: Place?): Boolean = sending.withLock {
        try {
            api.hello(request(place))
            known = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Presence", "сервер не принял приветствие", e)
        }
        known
    }

    suspend fun ensureKnown(): Boolean = known || hello(null)

    private fun request(place: Place?): HelloRequest = HelloRequest.newBuilder()
        .setInstallId(installId)
        .setPlatform(Platform.PLATFORM_ANDROID)
        .setOsVersion(Build.VERSION.RELEASE.orEmpty())
        .setAppVersion(BuildConfig.VERSION_NAME)
        .setAppBuild(BuildConfig.VERSION_CODE)
        .apply {
            if (place != null) {
                setLocation(
                    PbLocation.newBuilder().setLat(place.lat).setLng(place.lng).setAccuracyM(place.accuracyM)
                )
            }
        }
        .build()

    private companion object {
        const val KEY_ID = "install_id"
    }
}
