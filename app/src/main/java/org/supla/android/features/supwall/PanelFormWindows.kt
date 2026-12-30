package org.supla.android.features.supwall

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonColors
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

// Shared action colors for Wall Panel forms, independent of the light/dark theme.
// Shared green for the WallPanel header and active panel actions.
internal val PanelFormActionGreen = Color(0xFF12A71E)

@Composable
internal fun panelFormActionColors(): ButtonColors = ButtonDefaults.buttonColors(
  containerColor = PanelFormActionGreen, contentColor = Color.White
)

@Composable
internal fun panelFormDestructiveColors(): ButtonColors = ButtonDefaults.buttonColors(
  containerColor = Color(0xFFD32F2F), contentColor = Color.White
)

// Only windows belonging to our local panel are eligible for the saver.
// Never treat the system document picker, permission dialog or another app as a form.
internal object PanelFormWindows {
  private val windows = mutableMapOf<Window, Activity>()
  fun add(window: Window, activity: Activity) { windows[window] = activity }
  fun remove(window: Window) { windows.remove(window) }
  fun hasFocus(activity: Activity): Boolean = windows.any { (window, owner) ->
    owner === activity && window.decorView.hasWindowFocus()
  }
}

private tailrec fun Context.formActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.formActivity()
  else -> null
}

@Composable
private fun TrackPanelFormWindow(onDismissRequest: () -> Unit, autoDismiss: Boolean = true) {
  val allowAutoDismiss = rememberUpdatedState(autoDismiss)
  val dismiss = rememberUpdatedState(onDismissRequest)
  val window = (LocalView.current.parent as? DialogWindowProvider)?.window
  val activity = LocalContext.current.formActivity()
  DisposableEffect(window, activity) {
    val original = window?.callback
    if (window != null && original != null && activity != null) {
      val callback = object : Window.Callback by original {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
          PanelIdleClock.touch()
          return original.dispatchTouchEvent(event)
        }
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
          PanelIdleClock.touch()
          return original.dispatchKeyEvent(event)
        }
        override fun onWindowFocusChanged(hasFocus: Boolean) {
          if (hasFocus) PanelIdleClock.touch()
          original.onWindowFocusChanged(hasFocus)
        }
      }
      val hadKeepScreen = window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
      window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      window.callback = callback
      PanelFormWindows.add(window, activity)
      PanelIdleClock.touch()
      onDispose {
        PanelFormWindows.remove(window)
        if (window.callback === callback) window.callback = original
        if (!hadKeepScreen) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
      }
    } else onDispose { }
  }
  LaunchedEffect(window, activity) {
    if (window == null || activity == null) return@LaunchedEffect
    var attemptedAt = -1L
    while (isActive) {
      delay(250)
      val last = PanelIdleClock.lastInteraction
      if (allowAutoDismiss.value && !activity.isFinishing && !activity.isDestroyed && window.decorView.hasWindowFocus() &&
        SystemClock.elapsedRealtime() - last >= 120_000L && attemptedAt != last) {
        attemptedAt = last
        // Use the existing dismissal path; do not save or bypass operation guards.
        dismiss.value()
      }
    }
  }
}

@Composable
internal fun PanelFormAlertDialog(
  onDismissRequest: () -> Unit,
  confirmButton: @Composable () -> Unit,
  modifier: Modifier = Modifier,
  dismissButton: (@Composable () -> Unit)? = null,
  icon: (@Composable () -> Unit)? = null,
  title: (@Composable () -> Unit)? = null,
  text: (@Composable () -> Unit)? = null,
  properties: DialogProperties = DialogProperties(),
  autoDismiss: Boolean = true
) {
  AlertDialog(
    onDismissRequest = onDismissRequest,
    confirmButton = { TrackPanelFormWindow(onDismissRequest, autoDismiss); confirmButton() },
    modifier = modifier,
    dismissButton = dismissButton,
    icon = icon,
    title = title,
    text = text,
    properties = properties
  )
}

@Composable
internal fun PanelFormDialog(
  onDismissRequest: () -> Unit,
  properties: DialogProperties = DialogProperties(),
  autoDismiss: Boolean = true,
  content: @Composable () -> Unit
) {
  Dialog(onDismissRequest = onDismissRequest, properties = properties) {
    TrackPanelFormWindow(onDismissRequest, autoDismiss)
    content()
  }
}
