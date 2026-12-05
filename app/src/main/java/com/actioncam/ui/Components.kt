package com.actioncam.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Orange = Color(0xFFFF6A00)
val Graphite = Color(0xFF1C1C1E)
val PanelBg = Color(0xE61C1C1E)
val DimText = Color(0xFFA0A0A8)

@Composable
fun ActionTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Orange, onPrimary = Color.Black, background = Color.Black,
            surface = Graphite, onSurface = Color.White, onBackground = Color.White
        ),
        content = content
    )
}

@Composable
fun Chip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Orange else Color(0x33FFFFFF))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = if (!enabled) DimText else if (selected) Color.Black else Color.White,
            fontSize = 12.sp, fontWeight = FontWeight.Medium
        )
    }
}

@Composable
fun <T> ChipRow(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    enabled: (T) -> Boolean = { true },
    onSelect: (T) -> Unit
) {
    Column(Modifier.padding(vertical = 3.dp)) {
        Text(title, color = DimText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(top = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            options.forEach { o -> Chip(label(o), o == selected, enabled(o)) { onSelect(o) } }
        }
    }
}

@Composable
fun ToggleChip(label: String, on: Boolean, enabled: Boolean = true, onToggle: () -> Unit) {
    Chip(label + if (enabled) (if (on) " · ON" else " · OFF") else " · N/A", on, enabled, onToggle)
}

@Composable
fun LabeledSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean = true,
    steps: Int = 0,
    onChange: (Float) -> Unit
) {
    Column(Modifier.padding(vertical = 2.dp)) {
        Row {
            Text(label, color = DimText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Box(Modifier.weight(1f))
            Text(valueText, color = Color.White, fontSize = 11.sp)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            steps = steps,
            enabled = enabled,
            colors = SliderDefaults.colors(thumbColor = Orange, activeTrackColor = Orange)
        )
    }
}

@Composable
fun IconBtn(icon: ImageVector, desc: String, tint: Color = Color.White, bg: Color = Color(0x66000000), size: Int = 40, onClick: () -> Unit) {
    Box(
        Modifier.size(size.dp).clip(CircleShape).background(bg).clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = desc, tint = tint, modifier = Modifier.size((size * 0.55f).dp))
    }
}
