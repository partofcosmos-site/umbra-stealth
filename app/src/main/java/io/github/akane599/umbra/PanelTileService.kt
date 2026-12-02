package io.github.akane599.umbra

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.StringRes

/** A Quick Settings tile that starts or stops one session mode of [PanelService]. */
abstract class ModeTileService : TileService() {

    protected abstract val mode: PanelService.Mode
    protected abstract val startAction: String
    protected open val stopAction: String = PanelService.ACTION_STOP
    @get:StringRes protected abstract val label: Int
    @get:StringRes protected abstract val subActive: Int
    @get:StringRes protected abstract val subInactive: Int

    /** Close the shade before starting: the session is about the app underneath, not the shade. */
    protected open val collapseOnStart: Boolean = false
    protected open val requiresPrivilegedHelper: Boolean = false

    protected open fun isTileActive(): Boolean = PanelService.isActive(mode)

    protected open fun subtitleFor(active: Boolean): CharSequence =
        getString(if (active) subActive else subInactive)

    private fun isPrivilegedUnavailable(): Boolean {
        if (!requiresPrivilegedHelper) return false
        val priv = AppSettings(this).privilegeMode
        return priv == "shizuku" && PrivilegedBridge.shizukuState() != PrivilegedBridge.Companion.ShizukuState.READY
    }

    override fun onStartListening() {
        super.onStartListening()
        render(isTileActive())
        ScreenTimeout.recover(this)
    }

    override fun onClick() {
        super.onClick()
        if (isPrivilegedUnavailable()) {
            render(false)
            return
        }
        val starting = !isTileActive()
        val action = if (starting) startAction else stopAction
        val sent = if (starting && collapseOnStart) {
            launchCollapsed(action)
            true
        } else {
            val ok = PanelService.command(this, action, "tile")
            if (!ok) launchCollapsed(action)
            ok
        }
        render(if (sent) isTileActive() else false)
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun launchCollapsed(action: String) {
        val intent = Intent().setClassName(this, ActionActivity.SHORTCUT_ALIAS)
            .setAction(action)
            .putExtra(PanelService.EXTRA_SOURCE, "tile")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this, mode.ordinal + if (startAction == PanelService.ACTION_STEALTH) 10 else 0,
                    intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun render(active: Boolean) {
        val tile = qsTile ?: return
        if (!active && isPrivilegedUnavailable()) {
            tile.state = Tile.STATE_UNAVAILABLE
            tile.label = getString(label)
            tile.subtitle = getString(R.string.tile_sub_shizuku_off)
            tile.updateTile()
            return
        }
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(label)
        tile.subtitle = subtitleFor(active)
        tile.updateTile()
    }
}

/** Screen off (standard, decoupled from Stealth Mode). */
class PanelTileService : ModeTileService() {
    override val mode = PanelService.Mode.PANEL
    override val startAction = PanelService.ACTION_OFF
    override val stopAction = PanelService.ACTION_ON
    override val label = R.string.tile_label
    override val subActive = R.string.tile_sub_active
    override val subInactive = R.string.tile_sub_inactive
    override val requiresPrivilegedHelper = true
    override fun isTileActive(): Boolean = PanelService.isStandardPanelActive()

    companion object {
        private val ALL = listOf(PanelTileService::class.java, StealthTileService::class.java, LockTileService::class.java, AwakeTileService::class.java)

        fun refresh(context: Context) {
            for (c in ALL) runCatching { requestListeningState(context, ComponentName(context, c)) }
        }
    }
}

class LockTileService : ModeTileService() {
    override val mode = PanelService.Mode.LOCK
    override val startAction = PanelService.ACTION_LOCK
    override val label = R.string.lock_tile_label
    override val subActive = R.string.lock_tile_sub_active
    override val subInactive = R.string.lock_tile_sub_inactive
    override val collapseOnStart = true
}

class AwakeTileService : ModeTileService() {
    override val mode = PanelService.Mode.AWAKE
    override val startAction = PanelService.ACTION_AWAKE
    override val label = R.string.awake_tile_label
    override val subActive = R.string.awake_tile_sub_active
    override val subInactive = R.string.awake_tile_sub_inactive
}

/** Dedicated One UI 9 Stealth Mode tile — independent of PanelTileService, shows exit pattern & profile. */
class StealthTileService : ModeTileService() {
    override val mode = PanelService.Mode.PANEL
    override val startAction = PanelService.ACTION_STEALTH
    override val stopAction = PanelService.ACTION_ON
    override val label = R.string.stealth_tile_label
    override val subActive = R.string.stealth_tile_sub_active
    override val subInactive = R.string.stealth_tile_sub_inactive
    // Direct FGS start bypasses Android 17 BAL PendingIntent blocks; PanelService collapses shade via Shizuku.
    override val collapseOnStart = false
    override val requiresPrivilegedHelper = true

    override fun isTileActive(): Boolean = PanelService.isStealthActive()

    override fun subtitleFor(active: Boolean): CharSequence {
        val s = AppSettings(this)
        val prof = if (s.stealthProfile == AppSettings.PROFILE_GHOST) "Ghost Run" else "Dead Phone"
        return if (active) "${s.stealthPattern} · $prof" else prof
    }
}
