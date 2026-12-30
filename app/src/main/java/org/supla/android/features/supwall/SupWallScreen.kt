package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// SupWall initial public implementation, 2026-12-30.

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.supla.android.R
import org.supla.android.main.scaffold.LocalScaffoldPadding
import org.supla.android.main.scaffold.screenPaddings
import org.supla.android.main.topbar.ManageTopBar
import org.supla.android.main.topbar.TopBarState
import org.supla.android.main.view.StandardTopBar
import org.supla.core.shared.infrastructure.localizedString

@Composable
fun SupWallScreen() {
  Box(modifier = Modifier.fillMaxSize().screenPaddings(), contentAlignment = Alignment.Center) {
    Text(stringResource(R.string.supwall_no_modules))
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SupWallOfflineScreen() {
  ManageTopBar(state = TopBarState(title = localizedString(R.string.navbar_supwall)))
  Scaffold(topBar = { StandardTopBar(supWallBrand = true) }) { paddings ->
    CompositionLocalProvider(LocalScaffoldPadding provides paddings) {
      SupWallScreen()
    }
  }
}
