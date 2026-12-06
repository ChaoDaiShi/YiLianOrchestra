package com.yilian.orchestra

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService

internal const val OPEN_ASSISTANT = "com.yilian.orchestra.OPEN_ASSISTANT"
internal const val OPEN_TASK_BRIDGE = "com.yilian.orchestra.OPEN_TASK_BRIDGE"

abstract class OrchestraTileService(private val route: String) : TileService() {
    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun { openPage() } else openPage()
    }

    @Suppress("DEPRECATION")
    private fun openPage() {
        val intent = Intent(this, MainActivity::class.java).setAction(route)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            startActivityAndCollapse(intent)
        }
    }
}

class AssistantTileService : OrchestraTileService(OPEN_ASSISTANT)
class TaskBridgeTileService : OrchestraTileService(OPEN_TASK_BRIDGE)
