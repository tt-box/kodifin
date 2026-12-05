package io.github.ttbox.kodifin.assistant

import android.content.Context
import android.os.Build
import androidx.appfunctions.AppFunctionManager

/**
 * Adaptateur Android de [AppFunctionsToggle] (exclu de la couverture : appel système). Sans
 * effet si l'appareil ne prend pas en charge AppFunctions (Android 15 ou moins).
 */
class AndroidAppFunctionsToggle(context: Context) : AppFunctionsToggle {
    private val context = context.applicationContext

    override suspend fun setEnabled(functionIds: List<String>, enabled: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return
        val manager = AppFunctionManager.getInstance(context) ?: return
        val state = if (enabled) AppFunctionManager.APP_FUNCTION_STATE_ENABLED else AppFunctionManager.APP_FUNCTION_STATE_DISABLED
        functionIds.forEach { manager.setAppFunctionEnabled(it, state) }
    }
}
