package com.example.carnc.hum

import android.car.Car
import android.car.VehiclePropertyIds
import android.car.hardware.CarPropertyValue
import android.car.hardware.property.CarPropertyManager
import android.content.Context
import android.util.Log

/** The car's speed, when the driver allows it and the car shares it. */
class CarSpeed(private val context: Context) {
    /** Speed in mph, or null while unknown. */
    @Volatile var mph: Double? = null
        private set

    private var car: Car? = null
    private var manager: CarPropertyManager? = null

    private val callback by lazy { object : CarPropertyManager.CarPropertyEventCallback {
        @Suppress("DEPRECATION")
        override fun onChangeEvent(value: CarPropertyValue<*>) {
            // The car reports meters per second whatever its display shows.
            mph = (value.value as? Number)?.toDouble()
                ?.takeIf { value.status == CarPropertyValue.STATUS_AVAILABLE }
                ?.let { Math.abs(it) * MPH_PER_METER_PER_SECOND }
        }

        override fun onErrorEvent(propertyId: Int, areaId: Int) {
            mph = null
        }
    } }

    @Suppress("DEPRECATION") // The replacement calls don't exist on older vehicles.
    fun start() {
        stop()
        try {
            car = Car.createCar(context)
            val manager = car?.getCarManager(Car.PROPERTY_SERVICE) as? CarPropertyManager ?: return
            // The hum's pitch was measured against the speed on the display.
            val property = intArrayOf(
                VehiclePropertyIds.PERF_VEHICLE_SPEED_DISPLAY,
                VehiclePropertyIds.PERF_VEHICLE_SPEED
            ).firstOrNull { manager.getCarPropertyConfig(it) != null }
            if (property == null) {
                Log.i(TAG, "This vehicle doesn't share its speed with this app.")
                return
            }
            this.manager = manager
            manager.registerCallback(callback, property, UPDATES_PER_SECOND)
        } catch (e: SecurityException) {
            Log.i(TAG, "Not permitted to read the speed.", e)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Car service is not available.", e)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Speed is not supported.", e)
        } catch (e: LinkageError) {
            Log.w(TAG, "This system has no Car API.", e)
        }
    }

    @Suppress("DEPRECATION")
    fun stop() {
        manager?.unregisterCallback(callback)
        manager = null
        car?.disconnect()
        car = null
        mph = null
    }

    companion object {
        const val PERMISSION = Car.PERMISSION_SPEED
        private const val MPH_PER_METER_PER_SECOND = 2.236936
        private const val UPDATES_PER_SECOND = 10f
        private const val TAG = "CarSpeed"
    }
}
