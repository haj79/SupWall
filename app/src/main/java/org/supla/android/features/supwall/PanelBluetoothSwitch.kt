package org.supla.android.features.supwall

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.supla.android.R
import org.supla.android.features.localpanel.bleota.BleRadio

@Composable
internal fun PanelBluetoothSwitch(modifier: Modifier = Modifier) {
  val context = LocalContext.current
  var enabled by remember { mutableStateOf(BleRadio.enabled(context)) }
  var busy by remember { mutableStateOf(BleRadio.busy()) }
  var requested by remember { mutableStateOf(false) }
  val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
  val toggle = {
    requested = true
    BleRadio.execute {
      val ok = BleRadio.toggle(context.applicationContext)
      main.post {
        enabled = BleRadio.enabled(context)
        busy = BleRadio.busy()
        requested = false
        if (!ok) {
          // Ordinary, non-rooted tablets use Android's own Bluetooth settings.
          runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }
            .onFailure { android.widget.Toast.makeText(context, "Nie udało się przełączyć Bluetooth", android.widget.Toast.LENGTH_SHORT).show() }
        }
      }
    }
  }
  val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) toggle() }
  LaunchedEffect(Unit) { while (true) { enabled = BleRadio.enabled(context); busy = BleRadio.busy(); delay(750) } }
  IconButton(modifier = modifier.size(44.dp), enabled = !busy && !requested && context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH), onClick = {
    if (Build.VERSION.SDK_INT >= 31 && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
      permission.launch(Manifest.permission.BLUETOOTH_CONNECT)
    else toggle()
  }) {
    Icon(painterResource(R.drawable.ic_panel_bluetooth_on),
      contentDescription = if (enabled) "Wyłącz Bluetooth" else "Włącz Bluetooth",
      tint = if (enabled) Color.White else Color(0xFF303030),
      modifier = Modifier.size(28.dp))
  }
}
