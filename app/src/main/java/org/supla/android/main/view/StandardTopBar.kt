@file:OptIn(ExperimentalMaterial3Api::class)

package org.supla.android.main.view
/*
 Copyright (C) AC SOFTWARE SP. Z O.O.

 This program is free software; you can redistribute it and/or
 modify it under the terms of the GNU General Public License
 as published by the Free Software Foundation; either version 2
 of the License, or (at your option) any later version.

 This program is distributed in the hope that it will be useful,
 but WITHOUT ANY WARRANTY; without even the implied warranty of
 MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 GNU General Public License for more details.

 You should have received a copy of the GNU General Public License
 along with this program; if not, write to the Free Software
 Foundation, Inc., 59 Temple Place - Suite 330, Boston, MA  02111-1307, USA.
 */

// SupWall modification (2026-12-30): Render SupWall branding only in the local panel.

import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.supla.android.R
import org.supla.android.core.shared.invoke
import org.supla.android.core.ui.theme.Distance
import org.supla.android.core.ui.theme.SuplaTheme
import org.supla.android.main.LocalNavigator
import org.supla.android.main.topbar.LocalTopBarController
import org.supla.android.main.topbar.MockedTopBarController
import org.supla.android.main.topbar.NavigationType
import org.supla.android.main.topbar.TopBarAction
import org.supla.android.main.topbar.TopBarActions
import org.supla.android.main.topbar.TopBarController
import org.supla.android.main.topbar.TopBarSearchData
import org.supla.android.main.topbar.TopBarSearchState
import org.supla.android.tools.SuplaComponentPreview
import org.supla.android.ui.views.buttons.DrawerBackButton
import org.supla.android.ui.views.buttons.DrawerMenuButton
import org.supla.android.ui.views.buttons.IconButton
import org.supla.android.ui.views.texts.HeadlineSmall
import org.supla.core.shared.infrastructure.localizedString

@Composable
fun StandardTopBar(
  scrollBehavior: TopAppBarScrollBehavior? = null,
  supWallBrand: Boolean = false,
  modifier: Modifier = Modifier,
  supWallStartActions: @Composable () -> Unit = {},
  supWallEndActions: @Composable () -> Unit = {}
) {
  val topBarController = LocalTopBarController.current
  val topBarState = topBarController.state
  val searchState = topBarState.search
  val focusRequester = remember { FocusRequester() }

  LaunchedEffect(searchState?.data?.visible) {
    if (searchState?.data?.visible == true) {
      focusRequester.requestFocus()
    }
  }

  CenterAlignedTopAppBar(
    modifier = modifier,
    expandedHeight = if (supWallBrand) {
      // One bar replaces the previous 44 + 40 dp two-bar layout.
      48.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
    } else dimensionResource(R.dimen.top_bar_height),
    navigationIcon = {
      if (supWallBrand) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          NavigatorIcon()
          supWallStartActions()
        }
      } else {
        NavigatorIcon()
      }
    },
    title = {
      if (supWallBrand) {
        BoxWithConstraints {
          // Prefer the larger approved title on tablets. On a narrow phone
          // shrink the text only as much as needed to keep every action visible.
          val titleSize = when {
            maxWidth >= 240.dp -> 28.sp
            maxWidth >= 200.dp -> 25.sp
            maxWidth >= 165.dp -> 22.sp
            maxWidth >= 130.dp -> 19.sp
            else -> 16.sp
          }
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
              text = stringResource(R.string.navbar_supwall),
              style = MaterialTheme.typography.headlineSmall.copy(fontSize = titleSize, lineHeight = 32.sp),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              color = Color.White
            )
            Text(
              text = stringResource(R.string.supwall_tagline),
              color = Color.White,
              style = MaterialTheme.typography.labelSmall.copy(lineHeight = 11.sp),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis
            )
          }
        }
      } else if (searchState != null && searchState.data.visible) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          TopBarSearchField(
            searchText = searchState.data.query,
            selectionResetKey = searchState.observer,
            modifier = Modifier
              .weight(1f)
              .focusRequester(focusRequester)
          )
        }
      } else {
        HeadlineSmall(
          text = topBarState.title(),
          maxLines = 1,
          color = MaterialTheme.colorScheme.onPrimaryContainer,
          modifier = Modifier.clickable(
            enabled = searchState != null,
            onClick = { topBarController.setSearchVisible(true) }
          )
        )
      }
    },
    actions = {
      if (supWallBrand) supWallEndActions()
      if (!supWallBrand && searchState != null && !searchState.data.visible) {
        SearchIcon(topBarController)
      }
      TopBarActions(
        topBarState.actions,
        searchIconVisible = searchState != null && !searchState.data.visible
      )
    },
    colors = TopAppBarDefaults.topAppBarColors(
      containerColor = if (supWallBrand) Color(0xFF12A71E) else MaterialTheme.colorScheme.primaryContainer,
      scrolledContainerColor = if (supWallBrand) Color(0xFF12A71E) else MaterialTheme.colorScheme.primaryContainer
    ),
    scrollBehavior = scrollBehavior
  )
}

@Composable
private fun SearchIcon(
  topBarController: TopBarController,
  tint: Color = MaterialTheme.colorScheme.onPrimaryContainer
) {
  IconButton(
    R.drawable.ic_search,
    onClick = { topBarController.setSearchVisible(true) },
    contentDescription = stringResource(R.string.general_search),
    modifier = Modifier
      .size(40.dp),
    tint = tint
  )
}

@Composable
private fun NavigatorIcon(
  modifier: Modifier = Modifier
) {
  val topBarController = LocalTopBarController.current
  val topBarState = topBarController.state
  val navigator = LocalNavigator.current
  val backDispatcher = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
  when {
    topBarController.searchActive ->
      DrawerBackButton(
        onClick = { topBarController.setSearchVisible(false) },
        modifier = modifier
      )
    topBarState.navigationType == NavigationType.DRAWER -> {
      val scope = rememberCoroutineScope()
      val drawerState = LocalDrawerState.current
      DrawerMenuButton(
        onClick = { drawerState?.let { scope.launch { it.open() } } },
        modifier = modifier
      )
    }
    topBarState.navigationType == NavigationType.BACK ->
      DrawerBackButton(
        onClick = {
          if (topBarState.inSearch) {
            topBarController.updateSearchValue("")
          } else {
            backDispatcher?.onBackPressed() ?: navigator?.back()
          }
        },
        modifier = modifier
      )
    topBarState.navigationType == NavigationType.NONE -> {}
  }
}

@SuplaComponentPreview
@Composable
private fun Preview() {
  val previewAction = TopBarAction.DetailImpulseCounterSettings

  SuplaTheme {
    Column(
      modifier = Modifier.background(MaterialTheme.colorScheme.outline),
      verticalArrangement = Arrangement.spacedBy(Distance.tiny)
    ) {
      MockedTopBarController(
        title = localizedString(R.string.app_name),
        actions = listOf(previewAction)
      ) {
        StandardTopBar()
      }

      MockedTopBarController(
        title = localizedString(R.string.app_name),
        search = TopBarSearchState(
          data = TopBarSearchData(),
          observer = {}
        ),
        actions = listOf(previewAction)
      ) {
        StandardTopBar()
      }

      MockedTopBarController(
        search = TopBarSearchState(
          data = TopBarSearchData(visible = true),
          observer = {}
        ),
        actions = listOf(previewAction)
      ) {
        StandardTopBar()
      }

      MockedTopBarController(
        search = TopBarSearchState(
          data = TopBarSearchData(),
          observer = {}
        )
      ) {
        StandardTopBar()
      }

      MockedTopBarController(
        search = TopBarSearchState(
          data = TopBarSearchData(visible = true),
          observer = {}
        )
      ) {
        StandardTopBar()
      }
    }
  }
}
