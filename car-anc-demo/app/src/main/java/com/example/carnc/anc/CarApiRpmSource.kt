package com.example.carnc.anc

import android.car.Car
import android.car.VehiclePropertyIds
import android.car.hardware.CarPropertyValue
import android.car.hardware.property.CarPropertyManager
import android.content.Context
import android.util.Log

/**
 * Reads engine speed from the vehicle through the Android Automotive Car
 * API, and falls back to [fallback] when the vehicle won't provide it.
 *
 * Falling back is the normal case for a sideloaded or store-installed app:
 * [VehiclePropertyIds.ENGINE_RPM] needs `CAR_ENGINE_DETAILED`, which is only
 * granted to platform-signed or privileged system apps. Electric vehicles
 * have no engine speed to report at all.
 */
class CarApiRpmSource(
    private val context: Context,
    private val fallback: EngineRpmSource
) : EngineRpmSource {

    /** Latest vehicle RPM, or null while the vehicle isn't providing one. */
    @Volatile private var vehicleRpm: Double? = null
    private var car: Car? = null
    private var propertyManager: CarPropertyManager? = null

    val usingVehicle: Boolean get() = vehicleRpm != null

    private val propertyCallback by lazy { object : CarPropertyManager.CarPropertyEventCallback {
        @Suppress("DEPRECATION")
        override fun onChangeEvent(value: CarPropertyValue<*>) {
            vehicleRpm = if (value.status == CarPropertyValue.STATUS_AVAILABLE) {
                (value.value as? Number)?.toDouble()
            } else {
                null
            }
        }

        override fun onErrorEvent(propertyId: Int, areaId: Int) {
            Log.w(TAG, "Car property error for propertyId=$propertyId, areaId=$areaId")
            vehicleRpm = null
        }
    } }

    @Suppress("DEPRECATION") // The replacement calls don't exist on older vehicles.
    override fun start() {
        fallback.start()
        try {
            car = Car.createCar(context)
            val manager = car?.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager
            if (manager?.getCarPropertyConfig(VehiclePropertyIds.ENGINE_RPM) == null) {
                Log.i(TAG, "Engine RPM is not available to this app on this vehicle.")
                return
            }
            propertyManager = manager
            manager.registerCallback(
                propertyCallback,
                VehiclePropertyIds.ENGINE_RPM,
                CarPropertyManager.SENSOR_RATE_FASTEST
            )
        } catch (e: SecurityException) {
            Log.i(TAG, "Not permitted to read engine RPM.", e)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Car service is not available.", e)
        } catch (e: LinkageError) {
            Log.w(TAG, "This system has no Car API.", e)
        }
    }

    @Suppress("DEPRECATION")
    override fun stop() {
        propertyManager?.unregisterCallback(propertyCallback)
        propertyManager = null
        car?.disconnect()
        car = null
        vehicleRpm = null
        fallback.stop()
    }

    override fun currentRpm(): Double = vehicleRpm ?: fallback.currentRpm()

    private companion object {
        const val TAG = "CarApiRpmSource"
    }
}
