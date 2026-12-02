package io.github.akane599.umbra

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject

class CommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == PanelService.ACTION_STATUS) {
            val s = AppSettings(context)
            val json = JSONObject().apply {
                put("version", BuildConfig.VERSION_NAME)
                put("versionCode", BuildConfig.VERSION_CODE)
                put("state", PanelService.state.name)
                put("mode", PanelService.mode.name)
                put("stealthActive", PanelService.isStealthActive())
                put("profile", s.stealthProfile)
                put("blockSos", s.stealthBlockSos)
                put("radioBlackout", s.stealthRadioBlackout)
                put("sensorKill", s.stealthSensorKill)
                put("pattern", s.stealthPattern)
                put("shizuku", PrivilegedBridge.shizukuState().name)
            }.toString()
            resultCode = 0
            resultData = json
            Log.i(TAG, "STATUS: $json")
            return
        }
        if (action !in PanelService.ALL_ACTIONS) return
        if (action !in PanelService.SAFE_ACTIONS && !AppSettings(context).allowExternal) {
            Log.w(TAG, "external command rejected: $action (disabled in settings)")
            return
        }
        if (!PanelService.command(context, action, "broadcast")) {
            Log.w(TAG, "could not start service; use ActionActivity")
        }
    }

    private companion object {
        const val TAG = "CommandReceiver"
    }
}
