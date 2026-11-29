package com.shilapi.xcertplay.ext.geely.cluster

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.Proxy

internal data class GeelyKx11A2VhalSnapshot(
    val rpm: Float? = null,
    val rpmUpdatedAtMs: Long = 0L,
    val fuelLevelLiters: Float? = null,
    val fuelUpdatedAtMs: Long = 0L,
    val remainingRangeKm: Float? = null,
    val rangeUpdatedAtMs: Long = 0L,
    val tireFlKpa: Float? = null,
    val tireFrKpa: Float? = null,
    val tireRlKpa: Float? = null,
    val tireRrKpa: Float? = null,
    val tireUpdatedAtMs: Long = 0L,
) {
    fun freshRpm(nowMs: Long, maxAgeMs: Long = 3_000L): Float? =
        rpm?.takeIf { rpmUpdatedAtMs > 0L && nowMs - rpmUpdatedAtMs <= maxAgeMs }

    fun freshFuelLiters(nowMs: Long, maxAgeMs: Long = 60_000L): Float? =
        fuelLevelLiters?.takeIf { fuelUpdatedAtMs > 0L && nowMs - fuelUpdatedAtMs <= maxAgeMs }

    fun freshRemainingRangeKm(nowMs: Long, maxAgeMs: Long = 60_000L): Float? =
        remainingRangeKm?.takeIf { rangeUpdatedAtMs > 0L && nowMs - rangeUpdatedAtMs <= maxAgeMs }

    fun hasFreshTires(nowMs: Long, maxAgeMs: Long = 120_000L): Boolean =
        tireUpdatedAtMs > 0L && nowMs - tireUpdatedAtMs <= maxAgeMs &&
            (tireFlKpa != null || tireFrKpa != null || tireRlKpa != null || tireRrKpa != null)
}

/**
 * Pure-reflection HIDL `android.hardware.automotive.vehicle.V2_0.IVehicle` fallback reader for
 * Geely KX11-A2 (Android 11 / API 30) head units where AdaptAPI `ISensor` omits RPM, fuel liters,
 * remaining range, or TPMS tire pressure channels.
 *
 * Verified VHAL property IDs & scales:
 * - RPM primary: `0x21607cd1` (direct RPM)
 * - RPM secondary: `0x21401da3` (`raw / 2f` half-scale normalization, valid `0 <= rpm < 10000`)
 * - Fuel level: `0x21709008` (`raw / 1000f` -> Liters)
 * - Remaining range: `0x21708dec` (direct km)
 * - Tire pressures: `0x21708d95` (FL), `0x21708d96` (FR), `0x21708d97` (RL), `0x21708d98` (RR)
 *   (`raw / 10f` -> kPa, valid `1..1000`)
 */
internal object GeelyKx11A2VhalSource {
    private const val TAG = "GeelyKx11A2Vhal"

    private const val PROP_RPM_PRIMARY = 0x21607cd1
    private const val PROP_RPM_HALF_SCALE = 0x21401da3
    private const val PROP_FUEL_LEVEL_ML = 0x21709008
    private const val PROP_REMAINING_RANGE_KM = 0x21708dec
    private const val PROP_TIRE_FL = 0x21708d95
    private const val PROP_TIRE_FR = 0x21708d96
    private const val PROP_TIRE_RL = 0x21708d97
    private const val PROP_TIRE_RR = 0x21708d98

    private val ALL_PROPS = intArrayOf(
        PROP_RPM_PRIMARY,
        PROP_RPM_HALF_SCALE,
        PROP_FUEL_LEVEL_ML,
        PROP_REMAINING_RANGE_KM,
        PROP_TIRE_FL,
        PROP_TIRE_FR,
        PROP_TIRE_RL,
        PROP_TIRE_RR,
    )

    private val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 30_000L)
    private const val IVEHICLE_CLASS = "android.hardware.automotive.vehicle.V2_0.IVehicle"
    private const val IVEHICLE_CB_CLASS = "android.hardware.automotive.vehicle.V2_0.IVehicleCallback"
    private const val PROP_VALUE_CLASS = "android.hardware.automotive.vehicle.V2_0.VehiclePropValue"
    private const val SUB_OPTIONS_CLASS = "android.hardware.automotive.vehicle.V2_0.SubscribeOptions"
    private const val DEATH_RECIPIENT_CLASS = "android.os.IHwBinder\$DeathRecipient"

    private val lock = Any()
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var vehicleService: Any? = null
    private var callbackProxy: Any? = null
    private var deathProxy: Any? = null
    private var retryIndex: Int = 0
    private var lastPrimaryRpmAtMs: Long = 0L
    private var logger: (String) -> Unit = {}

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var snapshot: GeelyKx11A2VhalSnapshot = GeelyKx11A2VhalSnapshot()

    fun isEligibleDevice(): Boolean =
        GeelyVehicleDetector.isKx11A2() ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && GeelyVehicleDetector.isGeelyOrEcarx())

    fun latestSnapshot(): GeelyKx11A2VhalSnapshot = snapshot

    fun ensureStarted(log: (String) -> Unit = NOOP_LOG) {
        if (!isEligibleDevice()) return
        synchronized(lock) {
            if (log !== NOOP_LOG) logger = log
            if (running) return
            running = true
            retryIndex = 0
            if (workerThread == null) {
                val t = HandlerThread("geely-kx11a2-vhal").apply {
                    isDaemon = true
                    start()
                }
                workerThread = t
                workerHandler = Handler(t.looper)
            }
            workerHandler?.post { connectAndSubscribe() }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!running) return
            running = false
            workerHandler?.removeCallbacksAndMessages(null)
            val svc = vehicleService
            val cb = callbackProxy
            val death = deathProxy
            vehicleService = null
            callbackProxy = null
            deathProxy = null
            workerHandler?.post {
                if (svc != null && cb != null) {
                    unsubscribeAll(svc, cb)
                }
                if (svc != null && death != null) {
                    unlinkDeath(svc, death)
                }
            }
        }
    }

    private fun connectAndSubscribe() {
        if (!running) return
        val svc = getVhalService()
        if (svc == null) {
            scheduleReconnect()
            return
        }
        synchronized(lock) {
            if (!running) return
            vehicleService = svc
        }
        linkDeath(svc)
        val cb = createVehicleCallbackProxy()
        if (cb != null) {
            synchronized(lock) { callbackProxy = cb }
            subscribeAll(svc, cb)
        }
        readInitialValues(svc)
        retryIndex = 0
        emitLog("GeelyKx11A2Vhal: connected & subscribed (${ALL_PROPS.size} props)")
    }

    private fun scheduleReconnect() {
        if (!running) return
        val delay = RETRY_DELAYS_MS[retryIndex.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
        retryIndex = (retryIndex + 1).coerceAtMost(RETRY_DELAYS_MS.lastIndex)
        workerHandler?.postDelayed({ connectAndSubscribe() }, delay)
    }

    private fun getVhalService(): Any? = runCatching {
        val cls = Class.forName(IVEHICLE_CLASS)
        val getServiceString = cls.methods.firstOrNull {
            it.name == "getService" && it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java
        }
        if (getServiceString != null) {
            getServiceString.invoke(null, "default")
        } else {
            cls.methods.firstOrNull { it.name == "getService" && it.parameterTypes.isEmpty() }?.invoke(null)
        }
    }.onFailure { e ->
        emitLog("GeelyKx11A2Vhal: IVehicle.getService unavailable (${e.javaClass.simpleName})")
    }.getOrNull()

    private fun linkDeath(svc: Any) {
        runCatching {
            val deathIface = Class.forName(DEATH_RECIPIENT_CLASS)
            val binder = svc.javaClass.getMethod("asBinder").invoke(svc) ?: return
            val linkMethod = binder.javaClass.methods.firstOrNull {
                it.name == "linkToDeath" && it.parameterTypes.size == 2
            } ?: return
            val proxy = Proxy.newProxyInstance(
                deathIface.classLoader,
                arrayOf(deathIface),
            ) { proxyObj, method, args ->
                if (method.name == "serviceDied") {
                    emitLog("GeelyKx11A2Vhal: IVehicle serviceDied; scheduling reconnect")
                    synchronized(lock) {
                        vehicleService = null
                        callbackProxy = null
                        deathProxy = null
                    }
                    scheduleReconnect()
                    return@newProxyInstance null
                }
                when (method.name) {
                    "equals" -> proxyObj === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxyObj)
                    "toString" -> "GeelyKx11A2VhalDeathRecipient"
                    else -> null
                }
            }
            linkMethod.invoke(binder, proxy, 0L)
            synchronized(lock) { deathProxy = proxy }
        }
    }

    private fun unlinkDeath(svc: Any, death: Any) {
        runCatching {
            val binder = svc.javaClass.getMethod("asBinder").invoke(svc) ?: return
            val unlinkMethod = binder.javaClass.methods.firstOrNull {
                it.name == "unlinkToDeath" && it.parameterTypes.size == 1
            } ?: return
            unlinkMethod.invoke(binder, death)
        }
    }

    private fun createVehicleCallbackProxy(): Any? = runCatching {
        val cbIface = Class.forName(IVEHICLE_CB_CLASS)
        Proxy.newProxyInstance(
            cbIface.classLoader,
            arrayOf(cbIface),
        ) { proxyObj, method, args ->
            when (method.name) {
                "onPropertyEvent" -> {
                    val values = args?.firstOrNull() as? Iterable<*>
                    values?.forEach { propVal -> if (propVal != null) handlePropValue(propVal) }
                    null
                }
                "equals" -> proxyObj === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxyObj)
                "toString" -> "GeelyKx11A2VhalCallback"
                else -> null
            }
        }
    }.getOrNull()

    private fun subscribeAll(svc: Any, cb: Any) {
        val subMethod = svc.javaClass.methods.firstOrNull {
            it.name == "subscribe" && it.parameterTypes.size == 2
        } ?: return
        val optCls = runCatching { Class.forName(SUB_OPTIONS_CLASS) }.getOrNull() ?: return
        for (propId in ALL_PROPS) {
            runCatching {
                val opt = optCls.getDeclaredConstructor().newInstance()
                setField(opt, "propId", propId)
                setField(opt, "sampleRate", if (propId == PROP_RPM_PRIMARY || propId == PROP_RPM_HALF_SCALE) 10f else 1f)
                // SubscribeFlags.EVENTS_FROM_CAR = 0x1
                setField(opt, "flags", 1)
                val list = ArrayList<Any>(1).apply { add(opt) }
                subMethod.invoke(svc, cb, list)
            }
        }
    }

    private fun unsubscribeAll(svc: Any, cb: Any) {
        val unsubMethod = svc.javaClass.methods.firstOrNull {
            it.name == "unsubscribe" && it.parameterTypes.size == 2
        } ?: return
        for (propId in ALL_PROPS) {
            runCatching { unsubMethod.invoke(svc, cb, propId) }
        }
    }

    private fun readInitialValues(svc: Any) {
        val getMethod = svc.javaClass.methods.firstOrNull {
            it.name == "get" && it.parameterTypes.size == 2 && it.parameterTypes[1].isInterface
        } ?: return
        val propValCls = runCatching { Class.forName(PROP_VALUE_CLASS) }.getOrNull() ?: return
        val getCbIface = getMethod.parameterTypes[1]

        for (propId in ALL_PROPS) {
            runCatching {
                val req = propValCls.getDeclaredConstructor().newInstance()
                setField(req, "prop", propId)
                setField(req, "areaId", 0)
                val cb = Proxy.newProxyInstance(
                    getCbIface.classLoader,
                    arrayOf(getCbIface),
                ) { proxyObj, method, args ->
                    if (method.name == "onValues" && args != null && args.size >= 2) {
                        val status = (args[0] as? Number)?.toInt() ?: -1
                        val value = args[1]
                        if (status == 0 && value != null) {
                            handlePropValue(value)
                        }
                        return@newProxyInstance null
                    }
                    when (method.name) {
                        "equals" -> proxyObj === args?.firstOrNull()
                        "hashCode" -> System.identityHashCode(proxyObj)
                        "toString" -> "GeelyKx11A2VhalGetCb"
                        else -> null
                    }
                }
                getMethod.invoke(svc, req, cb)
            }
        }
    }

    private fun handlePropValue(propVal: Any) {
        if (!running) return
        val propId = (readField(propVal, "prop") as? Number)?.toInt() ?: return
        val status = (readField(propVal, "status") as? Number)?.toInt() ?: 0
        if (status != 0) return
        val rawValueObj = readField(propVal, "value") ?: return
        val num = extractFirstNumber(rawValueObj) ?: return
        if (!num.isFinite()) return

        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val cur = snapshot
            snapshot = when (propId) {
                PROP_RPM_PRIMARY -> {
                    if (num in 0f..9_999.9f) {
                        lastPrimaryRpmAtMs = now
                        cur.copy(rpm = num, rpmUpdatedAtMs = now)
                    } else {
                        cur
                    }
                }
                PROP_RPM_HALF_SCALE -> {
                    val normalized = num / 2f
                    val primaryRecent = lastPrimaryRpmAtMs > 0L && now - lastPrimaryRpmAtMs < 2_500L
                    if (!primaryRecent && normalized in 0f..9_999.9f) {
                        cur.copy(rpm = normalized, rpmUpdatedAtMs = now)
                    } else {
                        cur
                    }
                }
                PROP_FUEL_LEVEL_ML -> {
                    val liters = num / 1000f
                    if (liters in 0f..200f) cur.copy(fuelLevelLiters = liters, fuelUpdatedAtMs = now) else cur
                }
                PROP_REMAINING_RANGE_KM -> {
                    if (num in 0f..3000f) cur.copy(remainingRangeKm = num, rangeUpdatedAtMs = now) else cur
                }
                PROP_TIRE_FL -> decodeTireKpa(num)?.let { cur.copy(tireFlKpa = it, tireUpdatedAtMs = now) } ?: cur
                PROP_TIRE_FR -> decodeTireKpa(num)?.let { cur.copy(tireFrKpa = it, tireUpdatedAtMs = now) } ?: cur
                PROP_TIRE_RL -> decodeTireKpa(num)?.let { cur.copy(tireRlKpa = it, tireUpdatedAtMs = now) } ?: cur
                PROP_TIRE_RR -> decodeTireKpa(num)?.let { cur.copy(tireRrKpa = it, tireUpdatedAtMs = now) } ?: cur
                else -> cur
            }
        }
    }

    private fun decodeTireKpa(raw: Float): Float? {
        val scaled = raw / 10f
        if (!scaled.isFinite() || scaled < 1f || scaled > 1_000f) return null
        return GeelyVehicleTelemetryReader.normalizePressureToKpa(scaled)
    }

    private fun extractFirstNumber(rawValueObj: Any): Float? {
        for (fieldName in arrayOf("floatValues", "int32Values", "int64Values")) {
            val list = readField(rawValueObj, fieldName) as? List<*>
            val first = list?.firstOrNull() as? Number
            if (first != null) return first.toFloat()
        }
        val bytes = readField(rawValueObj, "bytes") as? List<*>
        if (!bytes.isNullOrEmpty()) {
            // Decode 1-byte or little-endian 2/4-byte unsigned/int payloads when vendor sends raw bytes
            val b0 = (bytes[0] as? Number)?.toInt()?.and(0xFF) ?: return null
            if (bytes.size == 1) return b0.toFloat()
            val b1 = (bytes[1] as? Number)?.toInt()?.and(0xFF) ?: return b0.toFloat()
            return (b0 or (b1 shl 8)).toFloat()
        }
        return null
    }

    private fun readField(target: Any, name: String): Any? = runCatching {
        val f = target.javaClass.getField(name)
        f.get(target)
    }.recoverCatching {
        val f = target.javaClass.getDeclaredField(name)
        f.isAccessible = true
        f.get(target)
    }.getOrNull()

    private fun setField(target: Any, name: String, value: Any) {
        runCatching {
            val f = target.javaClass.getField(name)
            f.set(target, value)
        }.onFailure {
            runCatching {
                val f = target.javaClass.getDeclaredField(name)
                f.isAccessible = true
                f.set(target, value)
            }
        }
    }

    private fun emitLog(msg: String) {
        Log.i(TAG, msg)
        runCatching { logger(msg) }
    }

    private val NOOP_LOG: (String) -> Unit = {}
}
