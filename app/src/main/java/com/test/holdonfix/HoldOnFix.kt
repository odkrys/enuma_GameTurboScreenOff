package com.test.holdonfix

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * Clears the "hold on" state that MIUI's Game Turbo "Turn off screen" leaves behind
 * when the keyguard is skipped (developer option), so later screen-offs pause apps normally.
 *
 * Scope: System Framework (package "android").
 *
 * Two pieces of state can get stuck:
 *  1. ActivityTaskManagerServiceImpl.sPackageHoldOn  (global; normally cleared by setLockScreenShown(false))
 *  2. ActivityRecord.mIsHoldOn                       (per activity; normally cleared by DisplayPolicy.applyKeyguardPolicy)
 */
class HoldOnFix : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "android") return
        val cl = lpparam.classLoader

        // 1) Remember which activity tokens get the hold-on flag.
        try {
            XposedHelpers.findAndHookMethod(
                WMS_LOCAL, cl, "setHoldOn",
                IBinder::class.java, java.lang.Boolean.TYPE,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val token = param.args[0] as? IBinder
                            val hold = param.args[1] as Boolean
                            synchronized(State.lock) {
                                State.wmInternal = param.thisObject
                                if (hold) {
                                    if (token != null && !State.heldTokens.contains(token)) {
                                        State.heldTokens.add(token)
                                        if (State.heldTokens.size > MAX_TOKENS) State.heldTokens.removeAt(0)
                                    }
                                } else {
                                    State.heldTokens.remove(token)
                                }
                            }
                        } catch (t: Throwable) {
                            log("setHoldOn hook error: $t")
                        }
                    }
                }
            )
            log("hooked WindowManagerService\$LocalService.setHoldOn")
        } catch (t: Throwable) {
            log("FAILED to hook setHoldOn: $t")
        }

        // 2) Detect when a package is put on hold, then watch for the screen coming back.
        try {
            XposedHelpers.findAndHookMethod(
                ATMS_IMPL, cl, "setPackageHoldOn",
                ATMS, String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val pkg = param.args[1] as? String
                            if (pkg.isNullOrEmpty()) return // the framework's own clear call
                            synchronized(State.lock) {
                                State.atmsImpl = param.thisObject
                                State.lastSetUptime = SystemClock.uptimeMillis()
                            }
                            ensureReceiver(param.thisObject)
                            log("hold-on set for $pkg")
                        } catch (t: Throwable) {
                            log("setPackageHoldOn hook error: $t")
                        }
                    }
                }
            )
            log("hooked ActivityTaskManagerServiceImpl.setPackageHoldOn")
        } catch (t: Throwable) {
            log("FAILED to hook setPackageHoldOn: $t")
        }
    }

    private fun ensureReceiver(impl: Any) {
        synchronized(State.lock) {
            if (State.receiverRegistered) return
            val ctx = XposedHelpers.getObjectField(impl, "mContext") as? Context
            if (ctx == null) {
                log("mContext is null, cannot register receiver")
                return
            }
            val thread = HandlerThread(TAG).apply { start() }
            val handler = Handler(thread.looper)
            State.context = ctx
            State.handler = handler

            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    when (intent.action) {
                        Intent.ACTION_USER_PRESENT -> schedule(500, "USER_PRESENT", requireNoKeyguard = false)
                        Intent.ACTION_SCREEN_ON -> schedule(1500, "SCREEN_ON", requireNoKeyguard = true)
                    }
                }
            }
            ctx.registerReceiver(receiver, filter, null, handler)
            State.receiverRegistered = true
            log("receiver registered")
        }
    }

    private fun schedule(delayMs: Long, why: String, requireNoKeyguard: Boolean) {
        val handler = State.handler ?: return
        handler.postDelayed({ clearHoldOn(why, requireNoKeyguard) }, delayMs)
    }

    private fun clearHoldOn(why: String, requireNoKeyguard: Boolean) {
        try {
            val ctx = State.context ?: return
            // Ignore events that arrive right after the hold-on was requested.
            if (SystemClock.uptimeMillis() - State.lastSetUptime < IGNORE_AFTER_SET_MS) return

            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isInteractive) return
            if (requireNoKeyguard) {
                val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                // Keyguard is up: the framework's normal unlock path will clear the state.
                if (km != null && km.isKeyguardLocked) return
            }

            val (tokens, wm, impl) = synchronized(State.lock) {
                Triple(ArrayList(State.heldTokens), State.wmInternal, State.atmsImpl)
            }

            // Per-activity flag.
            var clearedTokens = 0
            if (wm != null) {
                val paramTypes = arrayOf<Class<*>>(IBinder::class.java, java.lang.Boolean.TYPE)
                for (token in tokens) {
                    try {
                        XposedHelpers.callMethod(wm, "setHoldOn", paramTypes, token, false)
                        clearedTokens++
                    } catch (e: Throwable) {
                        log("clear token failed: $e")
                    }
                }
            }

            // Global flag.
            var before: String? = null
            if (impl != null) {
                val atms = XposedHelpers.getObjectField(impl, "mAtmService")
                val globalLock = atms?.let { XposedHelpers.getObjectField(it, "mGlobalLock") }
                before = if (globalLock != null) {
                    synchronized(globalLock) { clearGlobal(impl) }
                } else {
                    clearGlobal(impl)
                }
            }

            if (clearedTokens > 0 || before != null) {
                log("cleared on $why: tokens=$clearedTokens, sPackageHoldOn was $before")
            }
        } catch (t: Throwable) {
            log("clearHoldOn error: $t")
        }
    }

    /** Returns the previous value of sPackageHoldOn and sets it to null. */
    private fun clearGlobal(impl: Any): String? {
        val prev = XposedHelpers.getObjectField(impl, "sPackageHoldOn") as? String
        if (prev != null) XposedHelpers.setObjectField(impl, "sPackageHoldOn", null)
        return prev
    }

    private fun log(msg: String) {
        try { XposedBridge.log("[$TAG] $msg") } catch (_: Throwable) {}
        try { Log.i(TAG, msg) } catch (_: Throwable) {}
    }

    private object State {
        val lock = Any()
        val heldTokens = ArrayList<IBinder>()
        var wmInternal: Any? = null
        var atmsImpl: Any? = null
        var context: Context? = null
        var handler: Handler? = null
        var receiverRegistered = false
        @Volatile var lastSetUptime = 0L
    }

    private companion object {
        const val TAG = "HoldOnFix"
        const val ATMS_IMPL = "com.android.server.wm.ActivityTaskManagerServiceImpl"
        const val ATMS = "com.android.server.wm.ActivityTaskManagerService"
        const val WMS_LOCAL = "com.android.server.wm.WindowManagerService\$LocalService"
        const val MAX_TOKENS = 16
        const val IGNORE_AFTER_SET_MS = 1500L
    }
}
