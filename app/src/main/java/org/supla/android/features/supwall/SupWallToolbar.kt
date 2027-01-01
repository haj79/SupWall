package org.supla.android.features.supwall

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.supla.android.R
import org.supla.android.main.LocalNavigator
import org.supla.android.main.MainRoute
import org.supla.android.main.topbar.LocalTopBarController
import org.supla.android.main.topbar.TopBarEvent
import org.supla.android.main.view.StandardTopBar

/** Shared between the Scaffold's header and its SupWall content. */
@Stable
internal class SupWallToolbarState(editing: Boolean = false, showSystemInfo: Boolean = false) {
  var editing by mutableStateOf(editing)
  var showSystemInfo by mutableStateOf(showSystemInfo)
}

@Composable
internal fun rememberSupWallToolbarState(): SupWallToolbarState = rememberSaveable(
  saver = listSaver<SupWallToolbarState, Boolean>(
    save = { listOf(it.editing, it.showSystemInfo) },
    restore = { SupWallToolbarState(it[0], it[1]) }
  )
) { SupWallToolbarState() }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SupWallTopBar(
  state: SupWallToolbarState,
  connected: Boolean,
  scrollBehavior: TopAppBarScrollBehavior? = null
) {
  val navigator = LocalNavigator.current
  val topBarController = LocalTopBarController.current
  val scope = rememberCoroutineScope()
  StandardTopBar(
    scrollBehavior = scrollBehavior,
    supWallBrand = true,
    // These controls used to be inside the idle-tracked dashboard. Preserve
    // screensaver interaction now that they are in the Scaffold header.
    modifier = Modifier.pointerInput(Unit) {
      awaitPointerEventScope {
        while (true) {
          val event = awaitPointerEvent(PointerEventPass.Initial)
          if (event.changes.any { it.pressed }) PanelIdleClock.touch()
        }
      }
    },
    supWallStartActions = { PanelBluetoothSwitch(Modifier.size(40.dp)) },
    supWallEndActions = {
      IconButton(modifier = Modifier.size(40.dp), onClick = { state.editing = !state.editing }) {
        Icon(
          if (state.editing) Icons.Default.Check else Icons.Default.Edit,
          contentDescription = stringResource(if (state.editing) R.string.supwall_done else R.string.supwall_edit),
          tint = Color.White
        )
      }
      if (!connected) {
        IconButton(modifier = Modifier.size(40.dp), onClick = { navigator?.navigateTo(MainRoute.SupWallSettings(false)) }) {
          Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.suwall_settings), tint = Color.White)
        }
      }
      IconButton(modifier = Modifier.size(40.dp), onClick = { state.showSystemInfo = true }) {
        Icon(Icons.Default.Info, contentDescription = "System Info", tint = Color.White)
      }
      // A dedicated account action must remain visible even on the offline panel.
      IconButton(modifier = Modifier.size(40.dp), onClick = {
        if (connected) {
          scope.launch { topBarController.emit(TopBarEvent.OpenProfileSelector) }
        } else {
          navigator?.navigateTo(MainRoute.Profiles)
        }
      }) {
        Icon(
          painter = painterResource(R.drawable.profile_unselected),
          contentDescription = stringResource(R.string.profile_plural),
          tint = Color.White
        )
      }
    }
  )
}
