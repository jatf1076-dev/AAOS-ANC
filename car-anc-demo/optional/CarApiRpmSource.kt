package com.example.carnc.anc

import android.car.Car
import android.car.VehiclePropertyIds
import android.car.hardware.CarPropertyValue
import android.car.hardware.property.CarPropertyManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log

/**
 * Reads real engine speed from the vehicle over the Android Automotive Car
 * API, instead of a slider.
 *
 * SETUP -- this file is NOT part of the default build (see README.md,
 * "Wiring up real vehicle RPM"). To use it:
 *  1. Get a car-lib stub jar for your target API level (from Google's
 *     Android Automotive app-development setup) and drop it in app/libs/.
 *  2. Move this file into app/src/main/java/com/example/carnc/anc/.
 *  3. Uncomment the car-lib compileOnly(...) line in app/build.gradle.kts.
 *  4. Swap SimulatedRpmSource for CarApiRpmSource(this) in MainActivity.
 *
 * THE PERMISSION PROBLEM -- [VehiclePropertyIds.ENGINE_RPM] is guarded by
 * `android.car.permission.CAR_ENGINE_DETAILED`, a *signature*-level
 * permission. Android only grants signature permissions to apps signed
 * with the same certificate as the platform (or preinstalled as a
 * privileged system app) -- a regular app someone installs from a store
 * cannot obtain it on a production vehicle. This class will work in an AOSP
 * Automotive emulator you control the signing for, or if your app is
 * deployed as a system/OEM app; on anyone else's car, expect
 * registerCallback() below to throw SecurityException, and fall back to
 * SimulatedRpmSource.
 */
class CarApiRpmSource(private val context: Context) : EngineRpmSource {

    @Volatile private var latestRpm = 0.0
    private var car: Car? = null
    private var propertyManager: CarPropertyManager? = null

    private val propertyCallback = object : CarPropertyManager.CarPropertyEventCallback {
        override fun onChangeEvent(value: CarPropertyValue<*>) {
            if (value.propertyId == VehiclePropertyIds.ENGINE_RPM) {
                (value.value as? Number)?.let { latestRpm = it.toDouble() }
            }
        }

        override fun onErrorEvent(propertyId: Int, areaId: Int) {
            Log.w(TAG, "Car property error for propertyId=$propertyId, areaId=$areaId")
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val manager = car?.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager
            propertyManager = manager
            try {
                manager?.registerCallback(
                    propertyCallback,
                    VehiclePropertyIds.ENGINE_RPM,
                    CarPropertyManager.SENSOR_RATE_FASTEST
                )
            } catch (permissionDenied: SecurityException) {
                Log.e(
                    TAG,
                    "Missing android.car.permission.CAR_ENGINE_DETAILED -- this app " +
                        "isn't signed/privileged enough to read RPM on this vehicle. " +
                        "Fall back to SimulatedRpmSource.",
                    permissionDenied
                )
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            propertyManager = null
        }
    }

    override fun start() {
        car = Car.createCar(context, serviceConnection)
    }

    override fun stop() {
        propertyManager?.unregisterCallback(propertyCallback)
        car?.disconnect()
        car = null
    }

    override fun currentRpm(): Double = latestRpm

    companion object {
        private const val TAG = "CarApiRpmSource"
    }
}
