package app.commandcenter.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CC {
    val Navy = Color(0xFF0B1220)
    val Surface = Color(0xFF111A2D)
    val Card = Color(0xFF16223A)
    val Blue = Color(0xFF4C8DFF)
    val Violet = Color(0xFF8B7CFF)
    val Text = Color(0xFFE8EEF9)
    val Muted = Color(0xFF8FA0BC)
    val Good = Color(0xFF4CD8A0)
    val Warn = Color(0xFFFFB454)
    val Bad = Color(0xFFFF6B7A)
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = CC.Blue, secondary = CC.Violet, tertiary = CC.Good,
            background = CC.Navy, surface = CC.Surface, surfaceVariant = CC.Card,
            onPrimary = Color.White, onBackground = CC.Text, onSurface = CC.Text, onSurfaceVariant = CC.Muted,
            primaryContainer = Color(0xFF1E3A6E), onPrimaryContainer = CC.Text,
            secondaryContainer = Color(0xFF2B2760), onSecondaryContainer = CC.Text, error = CC.Bad
        ),
        content = content
    )
}

@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = CC.Card)
    ) { Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content) }
}

@Composable fun H2(text: String) = Text(text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = CC.Text)
@Composable fun Muted(text: String) = Text(text, fontSize = 13.sp, color = CC.Muted)

@Composable
fun Pill(text: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(text, fontSize = 13.sp) })
}

/** Standard screen: header (optional back arrow) + scrolling list of panels. */
@Composable
fun Screen(title: String, subtitle: String? = null, onBack: (() -> Unit)? = null, content: LazyListScope.() -> Unit) {
    LazyColumn(
        Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Back", tint = CC.Text) }
                Column {
                    Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = CC.Text)
                    if (subtitle != null) Muted(subtitle)
                }
            }
        }
        content()
    }
}

fun fmtDate(ms: Long): String = SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault()).format(Date(ms))
fun fmtDay(ms: Long): String = SimpleDateFormat("EEEE d MMM", Locale.getDefault()).format(Date(ms))
