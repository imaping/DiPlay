package com.shilapi.xcertplay.ext.geely.cluster

import android.content.Context
import android.os.Build
import android.util.Log
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Handles ECARX / Geely Android 11 (API 30, e.g. KX11-A2) Display 4 direct cluster activation via
 * `DimInteraction` + `INaviInteraction`:
 * - `IConnectable.registerConnectWatcher(...)` + `connect()`
 * - `INaviInteraction.registerNavigationInteractionCallback(...)`
 * - Activate: `setPresentationToDimSwitch(true)` + `notifyTurnByTurnStarted()`
 * - Release: `setPresentationToDimSwitch(false)` + `notifyTurnByTurnStopped()` + `notifyNavigationStatus(0)`
 *
 * On older Android 9 KX11 head units, `shouldUseDirectRoute()` returns `false` and the existing
 * `DimMenuInteraction.switchNaviMode(3/1)` path stays untouched.
 */
internal object GeelyApi30DimActivation {
    private const val TAG = "GeelyApi30Dim"
    private const val DIM_INTERACTION_CLASS = "com.ecarx.xui.adaptapi.diminteraction.DimInteraction"
    private const val CONNECTABLE_CLASS = "com.ecarx.xui.adaptapi.binder.IConnectable"

    private val lock = Any()
    private var dimInteraction: Any? = null
    private var naviInteraction: Any? = null
    private var connectWatcherRegistered: Boolean = false
    private var naviCallbackRegistered: Boolean = false

    @Volatile
    private var connected: Boolean = false

    @Volatile
    var ownedActive: Boolean = false
        private set

    fun shouldUseDirectRoute(context: Context? = null): Boolean =
        Build.VERSION.SDK_INT == Build.VERSION_CODES.R &&
            GeelyVehicleDetector.isGeelyOrEcarx(context)

    fun activate(context: Context, log: (String) -> Unit = {}): Boolean = synchronized(lock) {
        val app = context.applicationContext
        val dim = ensureDimInteractionLocked(app, log) ?: return false
        connectIfNeededLocked(dim, log)
        val navi = ensureNaviInteractionLocked(dim, log)
        if (navi != null) {
            registerNaviCallbackIfNeededLocked(navi, log)
        }
        val switchAccepted = invokePresentationToDimSwitch(dim, true, log)
        val tbtStarted = if (navi != null) invokeZeroArg(navi, "notifyTurnByTurnStarted", log) else false
        ownedActive = switchAccepted || tbtStarted
        log("GeelyApi30Dim: activate switch=$switchAccepted tbtStarted=$tbtStarted connected=$connected")
        switchAccepted || tbtStarted
    }

    fun reassert(context: Context, reason: String, log: (String) -> Unit = {}): Boolean = synchronized(lock) {
        val app = context.applicationContext
        val ok = activate(app, log)
        if (!ok) {
            resetLocked()
            val retryOk = activate(app, log)
            log("GeelyApi30Dim: reassert($reason) retry=$retryOk")
            return retryOk
        }
        true
    }

    fun release(log: (String) -> Unit = {}): Boolean = synchronized(lock) {
        val dim = dimInteraction ?: run {
            ownedActive = false
            return false
        }
        val switchOff = invokePresentationToDimSwitch(dim, false, log)
        val navi = naviInteraction ?: runCatching {
            findCompatibleMethod(dim.javaClass, "getNaviInteraction")?.invoke(dim)
        }.getOrNull()
        if (navi != null) {
            invokeZeroArg(navi, "notifyTurnByTurnStopped", log)
            invokeSingleIntArg(navi, "notifyNavigationStatus", 0, log)
        }
        ownedActive = false
        log("GeelyApi30Dim: release switchOff=$switchOff")
        switchOff
    }

    fun reset() = synchronized(lock) {
        resetLocked()
    }

    private fun resetLocked() {
        dimInteraction = null
        naviInteraction = null
        connectWatcherRegistered = false
        naviCallbackRegistered = false
        connected = false
    }

    private fun ensureDimInteractionLocked(app: Context, log: (String) -> Unit): Any? {
        dimInteraction?.let { return it }
        return runCatching {
            val cls = Class.forName(DIM_INTERACTION_CLASS)
            val created = cls.getMethod("create", Context::class.java).invoke(null, app)
            dimInteraction = created
            created
        }.onFailure { e ->
            log("GeelyApi30Dim: DimInteraction.create failed (${e.javaClass.simpleName})")
        }.getOrNull()
    }

    private fun connectIfNeededLocked(dim: Any, log: (String) -> Unit) {
        val connectableCls = runCatching { Class.forName(CONNECTABLE_CLASS) }.getOrNull() ?: return
        if (!connectableCls.isInstance(dim)) return
        if (!connectWatcherRegistered) {
            runCatching {
                val registerMethod = dim.javaClass.methods.firstOrNull {
                    it.name == "registerConnectWatcher" && it.parameterTypes.size == 1 && it.parameterTypes[0].isInterface
                }
                if (registerMethod != null) {
                    val watcherIface = registerMethod.parameterTypes[0]
                    val proxy = Proxy.newProxyInstance(
                        watcherIface.classLoader,
                        arrayOf(watcherIface),
                    ) { proxyObj, method, args ->
                        when (method.name) {
                            "onConnected" -> {
                                connected = true
                                log("GeelyApi30Dim: IConnectable.onConnected")
                                null
                            }
                            "onDisConnected", "onDisconnected" -> {
                                connected = false
                                log("GeelyApi30Dim: IConnectable.onDisconnected")
                                null
                            }
                            "equals" -> proxyObj === args?.firstOrNull()
                            "hashCode" -> System.identityHashCode(proxyObj)
                            "toString" -> "GeelyApi30DimConnectWatcher"
                            else -> defaultReturnFor(method.returnType)
                        }
                    }
                    registerMethod.invoke(dim, proxy)
                    connectWatcherRegistered = true
                }
            }.onFailure { e ->
                Log.w(TAG, "registerConnectWatcher failed", e)
            }
        }
        runCatching {
            findCompatibleMethod(dim.javaClass, "connect")?.invoke(dim)
        }
    }

    private fun ensureNaviInteractionLocked(dim: Any, log: (String) -> Unit): Any? {
        naviInteraction?.let { return it }
        return runCatching {
            val m = findCompatibleMethod(dim.javaClass, "getNaviInteraction") ?: return null
            val navi = m.invoke(dim)
            naviInteraction = navi
            navi
        }.onFailure { e ->
            log("GeelyApi30Dim: getNaviInteraction failed (${e.javaClass.simpleName})")
        }.getOrNull()
    }

    private fun registerNaviCallbackIfNeededLocked(navi: Any, log: (String) -> Unit) {
        if (naviCallbackRegistered) return
        runCatching {
            val reg = navi.javaClass.methods.firstOrNull {
                it.name == "registerNavigationInteractionCallback" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0].isInterface
            } ?: return
            val cbIface = reg.parameterTypes[0]
            val proxy = Proxy.newProxyInstance(
                cbIface.classLoader,
                arrayOf(cbIface),
            ) { proxyObj, method, args ->
                when (method.name) {
                    "equals" -> proxyObj === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxyObj)
                    "toString" -> "GeelyApi30NaviCallback"
                    else -> defaultReturnFor(method.returnType)
                }
            }
            reg.invoke(navi, proxy)
            naviCallbackRegistered = true
        }.onFailure { e ->
            log("GeelyApi30Dim: registerNavigationInteractionCallback failed (${e.javaClass.simpleName})")
        }
    }

    private fun invokePresentationToDimSwitch(dim: Any, enable: Boolean, log: (String) -> Unit): Boolean {
        val boolMethod = findCompatibleMethod(dim.javaClass, "setPresentationToDimSwitch", Boolean::class.javaPrimitiveType)
            ?: findCompatibleMethod(dim.javaClass, "setPresentationToDimSwitch", Boolean::class.javaObjectType)
        if (boolMethod != null) {
            return invokeBooleanOrVoid(dim, boolMethod, enable, log)
        }
        val intMethod = findCompatibleMethod(dim.javaClass, "setPresentationToDimSwitch", Int::class.javaPrimitiveType)
            ?: findCompatibleMethod(dim.javaClass, "setPresentationToDimSwitch", Int::class.javaObjectType)
        if (intMethod != null) {
            return invokeBooleanOrVoid(dim, intMethod, if (enable) 1 else 0, log)
        }
        return false
    }

    private fun invokeZeroArg(target: Any, name: String, log: (String) -> Unit): Boolean {
        val m = findCompatibleMethod(target.javaClass, name) ?: return false
        return invokeBooleanOrVoid(target, m, null, log)
    }

    private fun invokeSingleIntArg(target: Any, name: String, arg: Int, log: (String) -> Unit): Boolean {
        val m = findCompatibleMethod(target.javaClass, name, Int::class.javaPrimitiveType)
            ?: findCompatibleMethod(target.javaClass, name, Int::class.javaObjectType)
            ?: return false
        return invokeBooleanOrVoid(target, m, arg, log)
    }

    private fun invokeBooleanOrVoid(target: Any, method: Method, arg: Any?, log: (String) -> Unit): Boolean =
        runCatching {
            val result = if (arg == null) method.invoke(target) else method.invoke(target, arg)
            when (result) {
                is Boolean -> result
                else -> true
            }
        }.onFailure { e ->
            log("GeelyApi30Dim: ${method.name} failed (${e.javaClass.simpleName})")
        }.getOrDefault(false)

    private fun findCompatibleMethod(cls: Class<*>, name: String, vararg paramTypes: Class<*>?): Method? {
        val wanted = paramTypes.filterNotNull().toTypedArray()
        return cls.methods.firstOrNull { m ->
            m.name == name && m.parameterTypes.size == wanted.size &&
                m.parameterTypes.indices.all { idx -> m.parameterTypes[idx] == wanted[idx] }
        }
    }

    private fun defaultReturnFor(type: Class<*>): Any? = when (type) {
        Boolean::class.javaPrimitiveType -> false
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Float::class.javaPrimitiveType -> 0f
        Double::class.javaPrimitiveType -> 0.0
        Short::class.javaPrimitiveType -> 0.toShort()
        Byte::class.javaPrimitiveType -> 0.toByte()
        Char::class.javaPrimitiveType -> '\u0000'
        else -> null
    }
}
