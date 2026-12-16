package com.example.showwatcher.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.example.showwatcher.ui.common.formatPremiere
import com.example.showwatcher.ui.common.isoDateToPickerMillis
import com.example.showwatcher.ui.common.pickerMillisToIsoDate
import java.util.Calendar
import java.util.TimeZone

/** Shows a hand-entered premiere date (ISO "YYYY-MM-DD") with controls to set, change or clear it. */
@Composable
fun PremiereDateField(
    date: String?,
    onDateChange: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showPicker by remember { mutableStateOf(false) }

    Column(modifier = modifier) {
        Text(formatPremiere(date, isManual = true))
        Row {
            TextButton(onClick = { showPicker = true }) {
                Text(if (date == null) "Set date" else "Change")
            }
            if (date != null) {
                TextButton(onClick = { onDateChange(null) }) { Text("Clear") }
            }
        }
    }

    if (showPicker) {
        PremiereDatePickerDialog(
            initialDate = date,
            onConfirm = {
                showPicker = false
                onDateChange(it)
            },
            onDismiss = { showPicker = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PremiereDatePickerDialog(
    initialDate: String?,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val selectableDates = remember { TodayOrLater(Calendar.getInstance()) }
    val pickerState = rememberDatePickerState(
        initialSelectedDateMillis = initialDate?.let(::isoDateToPickerMillis),
        selectableDates = selectableDates,
    )
    val selected = pickerState.selectedDateMillis
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = { selected?.let { onConfirm(pickerMillisToIsoDate(it)) } },
                enabled = selected != null,
            ) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    ) {
        DatePicker(state = pickerState)
    }
}

/** "Today" is the device's local day, expressed as UTC midnight to match the picker's dates. */
@OptIn(ExperimentalMaterial3Api::class)
private class TodayOrLater(now: Calendar) : SelectableDates {
    private val currentYear = now.get(Calendar.YEAR)
    private val todayMillis = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        clear()
        set(currentYear, now.get(Calendar.MONTH), now.get(Calendar.DAY_OF_MONTH))
    }.timeInMillis

    override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis >= todayMillis

    override fun isSelectableYear(year: Int): Boolean = year >= currentYear
}
