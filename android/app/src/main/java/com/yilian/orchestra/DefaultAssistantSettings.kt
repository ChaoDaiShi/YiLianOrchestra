package com.yilian.orchestra

import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

@Composable
internal fun DefaultAssistantSettings() {
    val context = LocalContext.current
    val roles = remember(context) {
        if (Build.VERSION.SDK_INT >= 29) context.getSystemService(RoleManager::class.java) else null
    }
    fun isSelected() = roles?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
    var selected by remember { mutableStateOf(isSelected()) }
    var error by remember { mutableStateOf("") }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        selected = isSelected()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { selected = isSelected() }
    Panel {
        SectionTitle("系统助手入口")
        Hint(if (selected) "万象序已由系统选为助手。" else "在支持的设备上，可把万象序设为默认助手。")
        TextButton(onClick = {
            error = ""
            try {
                val picker = when {
                    roles == null || selected -> Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                    roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT) ->
                        roles.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
                    else -> Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                }
                launcher.launch(picker)
            } catch (_: ActivityNotFoundException) {
                error = "设备未提供助手选择器，可用快捷设置磁贴或悬浮入口。"
            }
        }) { Text(if (selected) "管理默认助手" else "从系统中选择") }
        if (error.isNotBlank()) Hint(error)
    }
}
