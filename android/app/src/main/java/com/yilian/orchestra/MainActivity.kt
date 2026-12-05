package com.yilian.orchestra

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val orchestraColors = lightColorScheme(
    primary = Color(0xFF255D4C),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD8EAE0),
    onPrimaryContainer = Color(0xFF12392D),
    secondary = Color(0xFF675129),
    secondaryContainer = Color(0xFFF3E7C9),
    onSecondaryContainer = Color(0xFF493713),
    background = Color(0xFFF6F5EF),
    onBackground = Color(0xFF202B24),
    surface = Color(0xFFFFFEF9),
    onSurface = Color(0xFF202B24),
    surfaceVariant = Color(0xFFE6EBE1),
    onSurfaceVariant = Color(0xFF46534A),
    outline = Color(0xFF747E73),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val model = ViewModelProvider(this)[OrchestraViewModel::class.java]
        setContent { MaterialTheme(colorScheme = orchestraColors) { OrchestraApp(model) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrchestraApp(model: OrchestraViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val detail = state.detail
    var localPage by rememberSaveable { mutableStateOf(false) }
    var assistantPage by rememberSaveable { mutableStateOf(true) }
    var fabricPage by rememberSaveable { mutableStateOf(false) }
    val messages = remember { SnackbarHostState() }
    LaunchedEffect(state.message) { state.message?.let { messages.showSnackbar(it); model.clearMessage() } }
    BackHandler(detail != null) { model.leaveGoal() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(if (detail == null) "忆涟·万象序" else "目标详情", fontWeight = FontWeight.SemiBold)
                },
                navigationIcon = {
                    if (detail != null) TextButton(onClick = model::leaveGoal) { Text("返回") }
                },
                actions = {
                    if (state.session != null && !localPage && !fabricPage && !assistantPage) {
                        TextButton(onClick = model::refresh, enabled = !state.busy) { Text("刷新") }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(messages) },
        bottomBar = {
            if (detail == null) NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(
                    selected = assistantPage,
                    onClick = { assistantPage = true; localPage = false; fabricPage = false },
                    icon = { TabMark(centered = true) },
                    label = { Text("助手") },
                )
                NavigationBarItem(
                    selected = !localPage && !fabricPage && !assistantPage,
                    onClick = { localPage = false; fabricPage = false; assistantPage = false },
                    icon = { TabMark(centered = true) },
                    label = { Text("目标") },
                )
                NavigationBarItem(
                    selected = localPage,
                    onClick = { localPage = true; fabricPage = false; assistantPage = false },
                    icon = { TabMark(centered = false) },
                    label = { Text("本机") },
                )
                NavigationBarItem(
                    selected = fabricPage,
                    onClick = { localPage = false; fabricPage = true; assistantPage = false },
                    icon = { TabMark(centered = false) },
                    label = { Text("流程") },
                )
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                detail != null -> GoalDetail(detail, state, model)
                assistantPage -> AssistantPane(model) { assistantPage = false; fabricPage = true }
                fabricPage -> FabricPane(state.session, state.busyWindow)
                localPage -> LocalSchedule(state, model)
                else -> GoalsHome(state, model)
            }
        }
    }
}

@Composable
private fun TabMark(centered: Boolean) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(20.dp)) {
        val line = 1.7.dp.toPx()
        if (centered) {
            drawCircle(color, radius = size.width * 0.42f, style = Stroke(line))
            drawCircle(color, radius = size.width * 0.17f)
        } else {
            val inset = size.width * 0.16f
            for (y in listOf(0.25f, 0.50f, 0.75f)) {
                drawLine(color, Offset(inset, size.height * y), Offset(size.width - inset, size.height * y), line)
            }
        }
    }
}

internal val contentPadding = PaddingValues(start = 20.dp, top = 12.dp, end = 20.dp, bottom = 26.dp)

@Composable
internal fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
internal fun SectionTitle(title: String) {
    Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
