package com.nurvpn.app.core

import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet

object TunnelState {
    @Volatile var isConnected: Boolean = false
        set(v) {
            Log.d("NurVPN-PING", "TunnelState.isConnected → $v")
            field = v
        }

    /** Xizmat va UI bitta jarayonda — holat o'zgarishini to'g'ridan-to'g'ri yetkazamiz. */
    private val listeners = CopyOnWriteArraySet<(String, String?) -> Unit>()

    fun addListener(l: (String, String?) -> Unit) { listeners.add(l) }
    fun removeListener(l: (String, String?) -> Unit) { listeners.remove(l) }
    fun notifyServiceState(state: String, err: String? = null) {
        for (l in listeners) runCatching { l(state, err) }
    }
}
