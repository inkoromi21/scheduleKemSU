package ru.schedulekemsu.app.ui.profile

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ru.schedulekemsu.app.ui.design.KemsuDimensions

@Composable
internal fun ProfilePage(
  itemKey: String,
  modifier: Modifier = Modifier,
  content: @Composable () -> Unit,
) {
  LazyColumn(
    modifier.fillMaxSize(),
    state = rememberLazyListState(),
    contentPadding = PaddingValues(
      start = KemsuDimensions.ScreenInset,
      end = KemsuDimensions.ScreenInset,
      top = KemsuDimensions.ProfileTop,
      bottom = KemsuDimensions.ContentInset,
    ),
  ) {
    item(key = itemKey) { content() }
  }
}
