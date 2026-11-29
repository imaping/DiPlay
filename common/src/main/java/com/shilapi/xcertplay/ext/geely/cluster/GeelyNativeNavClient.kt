package com.shilapi.xcertplay.ext.geely.cluster

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.hud.ClusterTurnGuidance
import com.shilapi.xcertplay.iap2.message.LaneGuidanceLane
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal enum class GeelyTrafficLightColor {
    RED,
    GREEN,
    YELLOW,
    UNKNOWN,
}

internal enum class GeelyTrafficLightDirection {
    STRAIGHT,
    LEFT,
    RIGHT,
    UTURN,
    NONE,
}

internal data class GeelyTrafficLight(
    val color: GeelyTrafficLightColor,
    val countdownSeconds: Int,
    val direction: GeelyTrafficLightDirection = GeelyTrafficLightDirection.NONE,
    val waitRound: Int = 0,
)

internal data class GeelyNativeNavSnapshot(
    val isNavigating: Boolean = false,
    val guidance: ClusterTurnGuidance? = null,
    val lanes: List<LaneGuidanceLane> = emptyList(),
    val trafficLights: List<GeelyTrafficLight> = emptyList(),
    val updatedAtMs: Long = 0L,
) {
    val hasVisualContent: Boolean
        get() = guidance != null || lanes.isNotEmpty() || trafficLights.isNotEmpty()
}

/**
 * Connects to the head-unit stock AMap / Geely Map AIDL JSON protocol service
 * (`com.autonavi.amapauto.aidl.json_protocol_service` in `com.geely.map`, with fallback to
 * `com.autonavi.amapauto`) to receive turn-by-turn guidance, lane recommendations, and traffic
 * light countdowns when CarPlay navigation is not active.
 *
 * Uses raw [Binder] transactions matching `IJsonProtocolInterface` (tx 1=request, 2=registerReceive,
 * 3=unregisterCallback) and `IJsonProtocolReceiveInterface` (tx 1=received, 2=receivedSync) so no
 * extra AIDL codegen or upstream build changes are needed.
 */
internal object GeelyNativeNavClient {
    private const val TAG = "GeelyNativeNav"
    private const val SERVICE_ACTION = "com.autonavi.amapauto.aidl.json_protocol_service"
    private const val CLIENT_ID = "DiPlay"
    private const val INTERFACE_PROTOCOL = "com.autonavi.amapauto.aidl.IJsonProtocolInterface"
    private const val INTERFACE_RECEIVE = "com.autonavi.amapauto.aidl.IJsonProtocolReceiveInterface"
    private const val TX_REGISTER_RECEIVE = 2
    private const val TX_UNREGISTER_CALLBACK = 3
    private const val TX_ON_RECEIVED = 1
    private const val TX_ON_RECEIVED_SYNC = 2

    private const val MAX_PACKET_BYTES = 64 * 1024
    private const val TRAFFIC_LIGHT_STALE_MS = 10_000L
    private const val GUIDANCE_STALE_MS = 30_000L
    private const val TICK_INTERVAL_MS = 1_000L

    private val CANDIDATE_PACKAGES = listOf("com.geely.map", "com.autonavi.amapauto")
    private val RECONNECT_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val observers = linkedMapOf<Any, (GeelyNativeNavSnapshot) -> Unit>()

    private var parserThread: HandlerThread? = null
    private var parserHandler: Handler? = null
    private var appContext: Context? = null
    private var logger: (String) -> Unit = {}

    @Volatile
    private var started: Boolean = false

    @Volatile
    private var bound: Boolean = false

    @Volatile
    private var remoteService: IBinder? = null

    private var retryIndex: Int = 0
    private var currentPackageIndex: Int = 0

    private var isNavigatingState: Boolean = false
    private var currentGuidance: ClusterTurnGuidance? = null
    private var currentGuidanceAtMs: Long = 0L
    private var currentLanes: List<LaneGuidanceLane> = emptyList()
    private var currentLanesAtMs: Long = 0L
    private var currentTrafficLights: List<GeelyTrafficLight> = emptyList()
    private var currentTrafficLightsAtMs: Long = 0L

    @Volatile
    var latestSnapshot: GeelyNativeNavSnapshot = GeelyNativeNavSnapshot()
        private set

    private val receiveBinder: Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(INTERFACE_RECEIVE)
                return true
            }
            when (code) {
                TX_ON_RECEIVED -> {
                    data.enforceInterface(INTERFACE_RECEIVE)
                    val payload = data.readString()
                    reply?.writeNoException()
                    enqueueRawPacket(payload)
                    return true
                }
                TX_ON_RECEIVED_SYNC -> {
                    data.enforceInterface(INTERFACE_RECEIVE)
                    val payload = data.readString()
                    enqueueRawPacket(payload)
                    reply?.writeNoException()
                    reply?.writeString("")
                    return true
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            remoteService = service
            retryIndex = 0
            val registered = registerCallback(service)
            emitLog("GeelyNativeNav: connected to ${name?.packageName ?: "?"} (registerReceive=$registered)")
            if (!registered) {
                scheduleReconnect()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            emitLog("GeelyNativeNav: service disconnected (${name?.packageName ?: "?"})")
            remoteService = null
            bound = false
            clearStateOnDisconnect()
            if (started) {
                scheduleReconnect()
            }
        }

        override fun onBindingDied(name: ComponentName?) {
            emitLog("GeelyNativeNav: binding died (${name?.packageName ?: "?"})")
            remoteService = null
            bound = false
            clearStateOnDisconnect()
            if (started) {
                scheduleReconnect()
            }
        }
    }

    private val reconnectRunnable = Runnable {
        if (started && !bound) {
            bindNextCandidate()
        }
    }

    private val staleTickerRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            parserHandler?.post { pruneStaleStateLocked() }
            mainHandler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    fun observe(
        context: Context,
        log: (String) -> Unit = NOOP_LOG,
        listener: (GeelyNativeNavSnapshot) -> Unit,
    ): () -> Unit {
        val app = context.applicationContext
        val token = Any()
        val initial = synchronized(lock) {
            appContext = app
            if (log !== NOOP_LOG) logger = log
            observers[token] = listener
            ensureStartedLocked()
            latestSnapshot
        }
        runOnMain { listener(initial) }
        return {
            synchronized(lock) {
                observers.remove(token)
                if (observers.isEmpty()) {
                    stopLocked()
                }
            }
        }
    }

    fun stopAll() {
        synchronized(lock) {
            observers.clear()
            stopLocked()
        }
    }

    private fun ensureStartedLocked() {
        if (started) return
        started = true
        retryIndex = 0
        currentPackageIndex = 0
        if (parserThread == null) {
            val thread = HandlerThread("geely-native-nav-parser").apply {
                isDaemon = true
                start()
            }
            parserThread = thread
            parserHandler = Handler(thread.looper)
        }
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(staleTickerRunnable)
        mainHandler.post { bindNextCandidate() }
        mainHandler.postDelayed(staleTickerRunnable, TICK_INTERVAL_MS)
    }

    private fun stopLocked() {
        if (!started) return
        started = false
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(staleTickerRunnable)
        val ctx = appContext
        val remote = remoteService
        remoteService = null
        val wasBound = bound
        bound = false
        if (remote != null) {
            unregisterCallback(remote)
        }
        if (wasBound && ctx != null) {
            runCatching { ctx.unbindService(serviceConnection) }
        }
        isNavigatingState = false
        currentGuidance = null
        currentLanes = emptyList()
        currentTrafficLights = emptyList()
        latestSnapshot = GeelyNativeNavSnapshot()
    }

    private fun bindNextCandidate() {
        val ctx = appContext ?: return
        if (!started || bound) return
        val pkg = CANDIDATE_PACKAGES[currentPackageIndex % CANDIDATE_PACKAGES.size]
        val intent = Intent(SERVICE_ACTION).setPackage(pkg)
        val ok = try {
            ctx.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (se: SecurityException) {
            emitLog("GeelyNativeNav: bind security error ($pkg): ${se.message}")
            false
        } catch (t: Throwable) {
            emitLog("GeelyNativeNav: bind error ($pkg): ${t.javaClass.simpleName}")
            false
        }
        if (ok) {
            bound = true
            emitLog("GeelyNativeNav: binding $pkg/$SERVICE_ACTION")
        } else {
            bound = false
            currentPackageIndex = (currentPackageIndex + 1) % CANDIDATE_PACKAGES.size
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (!started) return
        val delay = RECONNECT_DELAYS_MS[retryIndex.coerceAtMost(RECONNECT_DELAYS_MS.lastIndex)]
        retryIndex = (retryIndex + 1).coerceAtMost(RECONNECT_DELAYS_MS.lastIndex)
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delay)
    }

    private fun registerCallback(remote: IBinder): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(INTERFACE_PROTOCOL)
            data.writeString(CLIENT_ID)
            data.writeStrongBinder(receiveBinder)
            remote.transact(TX_REGISTER_RECEIVE, data, reply, 0)
            reply.readException()
            true
        } catch (t: Throwable) {
            emitLog("GeelyNativeNav: registerReceive failed: ${t.javaClass.simpleName}")
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun unregisterCallback(remote: IBinder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(INTERFACE_PROTOCOL)
            data.writeString(CLIENT_ID)
            data.writeStrongBinder(receiveBinder)
            remote.transact(TX_UNREGISTER_CALLBACK, data, reply, 0)
            reply.readException()
        } catch (_: Throwable) {
            // Remote may already be dead.
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun enqueueRawPacket(raw: String?) {
        if (!started || raw.isNullOrBlank()) return
        if (raw.length > MAX_PACKET_BYTES) return
        parserHandler?.post { parseAndApplyPacket(raw) }
    }

    private fun clearStateOnDisconnect() {
        parserHandler?.post {
            synchronized(lock) {
                isNavigatingState = false
                currentGuidance = null
                currentLanes = emptyList()
                currentTrafficLights = emptyList()
                publishLocked(SystemClock.elapsedRealtime())
            }
        }
    }

    private fun pruneStaleStateLocked() {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            var changed = false
            if (currentTrafficLights.isNotEmpty() && now - currentTrafficLightsAtMs > TRAFFIC_LIGHT_STALE_MS) {
                currentTrafficLights = emptyList()
                changed = true
            }
            if (currentGuidance != null && now - currentGuidanceAtMs > GUIDANCE_STALE_MS) {
                currentGuidance = null
                currentLanes = emptyList()
                isNavigatingState = false
                changed = true
            }
            if (currentLanes.isNotEmpty() && now - currentLanesAtMs > GUIDANCE_STALE_MS) {
                currentLanes = emptyList()
                changed = true
            }
            if (changed) {
                publishLocked(now)
            }
        }
    }

    private fun parseAndApplyPacket(raw: String) {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val protocolId = readInt(root, "protocolId", "protocolID") ?: -1
        val payload = root.optJSONObject("data") ?: root
        val now = SystemClock.elapsedRealtime()

        synchronized(lock) {
            var changed = false

            // 1. Navigation lifecycle status packets (AmapAuto standard protocolId 10019 / 10051)
            if (protocolId == 10019 || protocolId == 10051 ||
                payload.has("extraState") || payload.has("state") || payload.has("naviStatus")
            ) {
                val navState = parseNavigationStatus(payload, protocolId)
                if (navState == false) {
                    if (isNavigatingState || currentGuidance != null || currentLanes.isNotEmpty() || currentTrafficLights.isNotEmpty()) {
                        isNavigatingState = false
                        currentGuidance = null
                        currentLanes = emptyList()
                        currentTrafficLights = emptyList()
                        changed = true
                    }
                } else if (navState == true && !isNavigatingState) {
                    isNavigatingState = true
                    changed = true
                }
            }

            // 2. Turn-by-turn guidance (AmapAuto standard protocolId 10001 / 10065)
            val parsedGuidance = parseGuidance(payload, protocolId)
            if (parsedGuidance != null) {
                isNavigatingState = true
                currentGuidance = parsedGuidance
                currentGuidanceAtMs = now
                changed = true
            }

            // 3. Lane guidance (AmapAuto standard protocolId 10012 / 13012 or embedded in guide)
            val laneUpdate = parseLanes(payload, protocolId)
            if (laneUpdate != null) {
                currentLanes = laneUpdate
                currentLanesAtMs = now
                changed = true
            }

            // 4. Traffic light countdowns (AmapAuto protocolId 10064 / 13044 / 13045 / embedded)
            val lightUpdate = parseTrafficLights(payload, root, protocolId)
            if (lightUpdate != null) {
                currentTrafficLights = lightUpdate
                currentTrafficLightsAtMs = now
                changed = true
            }

            if (changed) {
                publishLocked(now)
            }
        }
    }

    private fun publishLocked(now: Long) {
        val next = GeelyNativeNavSnapshot(
            isNavigating = isNavigatingState,
            guidance = currentGuidance,
            lanes = currentLanes,
            trafficLights = currentTrafficLights,
            updatedAtMs = now,
        )
        if (next.isNavigating == latestSnapshot.isNavigating &&
            next.guidance == latestSnapshot.guidance &&
            next.lanes == latestSnapshot.lanes &&
            next.trafficLights == latestSnapshot.trafficLights
        ) {
            return
        }
        latestSnapshot = next
        val listeners = observers.values.toList()
        if (listeners.isNotEmpty()) {
            runOnMain {
                listeners.forEach { cb -> runCatching { cb(next) } }
            }
        }
    }

    /**
     * Parses AmapAuto navigation state notifications:
     * - `10019` (`state` / `extraState`): 8=nav started, 10=sim nav started, 9=nav stopped,
     *   12=sim nav stopped, 2=app exit, 39=cruise/exit nav.
     */
    private fun parseNavigationStatus(payload: JSONObject, protocolId: Int): Boolean? {
        val explicitBool = readBoolean(payload, "isNavigating", "navigating", "isNavi")
        if (explicitBool != null) return explicitBool
        val state = readInt(payload, "state", "extraState", "naviStatus", "status") ?: return null
        if (protocolId == 10019) {
            return when (state) {
                8, 10 -> true
                2, 9, 12, 39 -> false
                else -> null
            }
        }
        return when (state) {
            1, 8, 10 -> true
            0, 2, 9, 12 -> false
            else -> null
        }
    }

    private fun parseGuidance(payload: JSONObject, protocolId: Int): ClusterTurnGuidance? {
        val hasGuideFields = payload.has("icon") ||
            payload.has("iconType") ||
            payload.has("segRemainDis") ||
            payload.has("segRemainDistance") ||
            payload.has("nextRoadName")
        if (!hasGuideFields && protocolId != 10001 && protocolId != 10065) return null

        val icon = readInt(payload, "icon", "iconType", "maneuverIcon", "turnIcon") ?: return null
        val distanceMeters = readInt(payload, "segRemainDis", "segRemainDistance", "remainDistance", "nextDis")
            ?.coerceAtLeast(0) ?: return null
        val road = readString(payload, "nextRoadName", "nextRoad", "curRoadName", "roadName")
            .orEmpty()
            .trim()
        val roundaboutExit = readInt(payload, "roundAboutNum", "roundaboutNum", "roundaboutExit")
            ?.coerceAtLeast(0) ?: 0
        val remainingMeters = readLong(payload, "routeRemainDis", "routeRemainDistance", "totalRemainDis")
            ?.takeIf { it >= 0L }
        val remainingSeconds = readLong(payload, "routeRemainTime", "routeRemainSec", "totalRemainTime")
            ?.takeIf { it >= 0L }
        val arrivalEpochSeconds = remainingSeconds?.let { (System.currentTimeMillis() / 1000L) + it }

        return ClusterTurnGuidance(
            icon = icon,
            roundaboutExit = roundaboutExit,
            distanceMeters = distanceMeters,
            road = road,
            arrivalEpochSeconds = arrivalEpochSeconds,
            remainingSeconds = remainingSeconds,
            remainingMeters = remainingMeters,
        )
    }

    private fun parseLanes(payload: JSONObject, protocolId: Int): List<LaneGuidanceLane>? {
        // Explicit hide flag in AmapAuto lane packets (e.g. isShow == false / laneShow == 0)
        val showFlag = readBoolean(payload, "isShow", "laneShow", "showLane", "show")
        if (showFlag == false && (protocolId == 10012 || protocolId == 13012 ||
                payload.has("driveWayInfo") || payload.has("laneInfo") || payload.has("frontLane"))
        ) {
            return emptyList()
        }

        val objArray = payload.optJSONArray("driveWayInfo")
            ?: payload.optJSONArray("laneInfo")
            ?: payload.optJSONArray("lanes")
            ?: payload.optJSONArray("laneList")
        if (objArray != null) {
            val out = ArrayList<LaneGuidanceLane>(objArray.length())
            for (i in 0 until objArray.length()) {
                val item = objArray.optJSONObject(i) ?: continue
                val backCode = readInt(item, "backgroundLane", "backLane", "driveWayBackIcon", "laneBackIcon", "icon")
                    ?: continue
                val frontCode = readInt(item, "frontLane", "driveWayFrontIcon", "laneFrontIcon", "recommendIcon")
                    ?: -1
                val advised = readBoolean(item, "isRecommended", "recommended", "advised")
                    ?: (frontCode in 0..30 && frontCode != 255)
                val angle = mapAmapLaneCodeToAngle(backCode)
                val highlightAngle = if (advised) {
                    if (frontCode in 0..30 && frontCode != 255) mapAmapLaneCodeToAngle(frontCode) else angle
                } else {
                    null
                }
                out.add(
                    LaneGuidanceLane(
                        index = readInt(item, "number", "no", "index") ?: i,
                        status = if (advised) 2 else 0,
                        angle = angle,
                        highlightAngle = highlightAngle,
                    ),
                )
            }
            return out
        }

        val backArr = payload.optJSONArray("backLane") ?: payload.optJSONArray("backgroundLane")
        val frontArr = payload.optJSONArray("frontLane") ?: payload.optJSONArray("recommendLane")
        if (backArr != null) {
            val count = backArr.length()
            val out = ArrayList<LaneGuidanceLane>(count)
            for (i in 0 until count) {
                val backCode = backArr.optInt(i, -1)
                if (backCode < 0 || backCode == 255) continue
                val frontCode = frontArr?.optInt(i, 255) ?: 255
                val advised = frontCode in 0..30 && frontCode != 255
                val angle = mapAmapLaneCodeToAngle(backCode)
                val highlightAngle = if (advised) mapAmapLaneCodeToAngle(frontCode) else null
                out.add(
                    LaneGuidanceLane(
                        index = i,
                        status = if (advised) 2 else 0,
                        angle = angle,
                        highlightAngle = highlightAngle,
                    ),
                )
            }
            return out
        }

        return null
    }

    private fun parseTrafficLights(
        payload: JSONObject,
        root: JSONObject,
        protocolId: Int,
    ): List<GeelyTrafficLight>? {
        val isTrafficProtocol = protocolId == 10064 || protocolId == 13044 || protocolId == 13045 || protocolId == 10052
        val listArray: JSONArray? = payload.optJSONArray("trafficLightInfos")
            ?: payload.optJSONArray("trafficLightInfo")
            ?: payload.optJSONArray("lightInfos")
            ?: payload.optJSONArray("lightList")
            ?: payload.optJSONArray("lights")
            ?: root.optJSONArray("trafficLightInfos")
            ?: root.optJSONArray("trafficLightInfo")

        if (listArray != null) {
            val result = ArrayList<GeelyTrafficLight>(listArray.length())
            for (i in 0 until listArray.length()) {
                val item = listArray.optJSONObject(i) ?: continue
                parseSingleTrafficLight(item)?.let(result::add)
            }
            return result
        }

        val singleObj = payload.optJSONObject("trafficLightInfo")
            ?: payload.optJSONObject("trafficLight")
            ?: payload.optJSONObject("lightInfo")
        if (singleObj != null) {
            val light = parseSingleTrafficLight(singleObj)
            return if (light != null) listOf(light) else emptyList()
        }

        val hasFlatLight = payload.has("redLightCountDown") ||
            payload.has("trafficLightCountdown") ||
            payload.has("lightCountdown") ||
            (isTrafficProtocol && (payload.has("lightState") || payload.has("status") || payload.has("countdown") || payload.has("countDown")))
        if (hasFlatLight) {
            val light = parseSingleTrafficLight(payload)
            return if (light != null) listOf(light) else emptyList()
        }

        return null
    }

    private fun parseSingleTrafficLight(obj: JSONObject): GeelyTrafficLight? {
        val countdown = readInt(
            obj,
            "redLightCountDown",
            "trafficLightCountdown",
            "lightCountdown",
            "countdown",
            "countDown",
            "remainTime",
            "waitTime",
            "second",
            "seconds",
        ) ?: -1
        val color = parseTrafficLightColor(obj)
        if (color == GeelyTrafficLightColor.UNKNOWN && countdown <= 0) return null
        if (countdown < 0 || countdown > 999) return null
        val direction = parseTrafficLightDirection(obj)
        val waitRound = readInt(obj, "waitNum", "waitRound", "rounds")?.coerceAtLeast(0) ?: 0
        return GeelyTrafficLight(
            color = if (color == GeelyTrafficLightColor.UNKNOWN) GeelyTrafficLightColor.RED else color,
            countdownSeconds = countdown,
            direction = direction,
            waitRound = waitRound,
        )
    }

    private fun parseTrafficLightColor(obj: JSONObject): GeelyTrafficLightColor {
        val rawStr = readString(obj, "lightColor", "color", "lightState", "state", "status")
            ?.trim()
            ?.lowercase(Locale.ROOT)
        if (!rawStr.isNullOrEmpty()) {
            when {
                "red" in rawStr || "红" in rawStr -> return GeelyTrafficLightColor.RED
                "green" in rawStr || "绿" in rawStr -> return GeelyTrafficLightColor.GREEN
                "yellow" in rawStr || "amber" in rawStr || "黄" in rawStr -> return GeelyTrafficLightColor.YELLOW
            }
        }
        val code = readInt(obj, "lightState", "lightColor", "status", "state", "type") ?: return GeelyTrafficLightColor.UNKNOWN
        // Standard AmapAuto light states: 1/2=Red/Wait, 3=Green, 4=Yellow (0=None/Hidden)
        return when (code) {
            1, 2 -> GeelyTrafficLightColor.RED
            3 -> GeelyTrafficLightColor.GREEN
            4 -> GeelyTrafficLightColor.YELLOW
            else -> GeelyTrafficLightColor.UNKNOWN
        }
    }

    private fun parseTrafficLightDirection(obj: JSONObject): GeelyTrafficLightDirection {
        val rawStr = readString(obj, "dir", "direction", "lightDir", "arrow")
            ?.trim()
            ?.lowercase(Locale.ROOT)
        if (!rawStr.isNullOrEmpty()) {
            when {
                "uturn" in rawStr || "u_turn" in rawStr || "掉头" in rawStr -> return GeelyTrafficLightDirection.UTURN
                "left" in rawStr || "左" in rawStr -> return GeelyTrafficLightDirection.LEFT
                "right" in rawStr || "右" in rawStr -> return GeelyTrafficLightDirection.RIGHT
                "straight" in rawStr || "直" in rawStr -> return GeelyTrafficLightDirection.STRAIGHT
            }
        }
        val code = readInt(obj, "dir", "direction", "lightDir", "laneDir") ?: return GeelyTrafficLightDirection.NONE
        return when (code) {
            1 -> GeelyTrafficLightDirection.LEFT
            2 -> GeelyTrafficLightDirection.RIGHT
            4, 0 -> GeelyTrafficLightDirection.STRAIGHT
            7, 8 -> GeelyTrafficLightDirection.UTURN
            else -> GeelyTrafficLightDirection.NONE
        }
    }

    private fun mapAmapLaneCodeToAngle(code: Int): Int = when (code) {
        0 -> 0       // Straight
        1 -> -90     // Left
        2 -> -45     // Straight + Left
        3 -> 90      // Right
        4 -> 45      // Straight + Right
        5 -> 180     // Left U-turn
        6 -> -90     // Left + Right
        7 -> 0       // Straight + Left + Right
        8 -> 180     // Right U-turn
        9 -> 0       // Straight + Left U-turn
        10 -> -90    // Left + Left U-turn
        11 -> -90    // Left + Left U-turn
        13 -> -45    // Slight left
        14 -> 45     // Slight right
        else -> 0
    }

    private fun readInt(obj: JSONObject, vararg keys: String): Int? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.opt(k)
            when (v) {
                is Number -> return v.toInt()
                is String -> v.trim().toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun readLong(obj: JSONObject, vararg keys: String): Long? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.opt(k)
            when (v) {
                is Number -> return v.toLong()
                is String -> v.trim().toLongOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun readString(obj: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val s = obj.optString(k, "").trim()
            if (s.isNotEmpty() && !s.equals("null", ignoreCase = true)) return s
        }
        return null
    }

    private fun readBoolean(obj: JSONObject, vararg keys: String): Boolean? {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.opt(k)
            when (v) {
                is Boolean -> return v
                is Number -> return v.toInt() != 0
                is String -> when (v.trim().lowercase(Locale.ROOT)) {
                    "true", "1", "yes", "y" -> return true
                    "false", "0", "no", "n" -> return false
                }
            }
        }
        return null
    }

    private fun runOnMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private fun emitLog(msg: String) {
        Log.i(TAG, msg)
        runCatching { logger(msg) }
    }

    private val NOOP_LOG: (String) -> Unit = {}
}
