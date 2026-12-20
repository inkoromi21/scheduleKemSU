package ru.schedulekemsu.app.ui.profile

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ru.schedulekemsu.app.ScheduleViewModel
import ru.schedulekemsu.app.ui.state.CacheSettingsUiState
import ru.schedulekemsu.app.ui.design.KemsuButton
import ru.schedulekemsu.app.ui.design.KemsuCard
import ru.schedulekemsu.app.ui.design.KemsuDialog
import ru.schedulekemsu.app.ui.design.KemsuDimensions
import ru.schedulekemsu.app.ui.design.KemsuLoadingSkeleton
import ru.schedulekemsu.app.ui.design.KemsuText

@Composable
internal fun CacheSettings(state: CacheSettingsUiState, model: ScheduleViewModel) {
    var confirmation by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    LaunchedEffect(state.profile, state.saved) { model.loadCacheUsage() }
    val canClear = !state.busy && !state.cacheClearing && !state.logoutPending
    val canMeasure = !state.cacheClearing && !state.cacheUsageLoading && !state.logoutPending

    KemsuCard(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ProfileHeading("Локальное хранилище")
        val usage = state.cacheUsage
        if (usage != null) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                ProfileNote("Всего на диске")
                Text(
                    Formatter.formatFileSize(context, usage.total),
                    color = MaterialTheme.colorScheme.primary,
                    style = KemsuText.DetailTitle
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            CacheSizeRow("Расписания и справочники", Formatter.formatFileSize(context, usage.shared))
            CacheSizeRow("Личный кеш и сохранённые настройки", Formatter.formatFileSize(context, usage.personal))
            CacheSizeRow("Фотографии в личном кеше", Formatter.formatFileSize(context, usage.photos))
            CacheSizeRow("Прочие временные файлы", Formatter.formatFileSize(context, usage.temporary))
            ProfileNote(
                "Размеры включают служебные данные. Фото входят в личный кеш. Здесь указан их размер до кодирования и шифрования. " +
                    "Файлы авторизации и темы в этот объём не входят."
            )
        } else if (!state.cacheUsageLoading && !state.cacheClearing && state.cacheMessage == null) {
            ProfileNote("Объём хранилища ещё не определён.")
        }
        if (state.cacheUsageLoading || state.cacheClearing) {
            KemsuLoadingSkeleton()
        }
        state.cacheMessage?.let { ProfileNote(it, announce = true) }
        KemsuButton("Обновить размер", model::loadCacheUsage, Modifier.fillMaxWidth(), enabled = canMeasure, secondary = true)
        KemsuButton(
            "Очистить кеш", { confirmation = true }, Modifier.fillMaxWidth(),
            enabled = canClear, secondary = true, destructive = true
        )
    }

    if (confirmation) {
        KemsuDialog(
            onDismissRequest = { confirmation = false },
            title = { Text("Очистить кеш?") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(KemsuDimensions.Gap)
                ) {
                    Text("Сохранённые расписания, справочники, фотографии и другие данные кеша будут удалены. Это временно ограничит работу без интернета.")
                    Text("Личное расписание загрузится при обычном обновлении, остальные данные — по графику синхронизации.")
                    Text("Авторизация, персональные настройки и тема сохранятся.")
                }
            },
            confirmButton = {
                KemsuButton("Очистить", {
                    confirmation = false
                    model.clearCache()
                }, enabled = canClear, destructive = true)
            },
            dismissButton = { KemsuButton("Отмена", { confirmation = false }, secondary = true) }
        )
    }
}

@Composable
private fun CacheSizeRow(label: String, size: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            label, Modifier.weight(2f),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium
        )
        Text(
            size, Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.End
        )
    }
}
