package com.yilian.orchestra

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

internal const val OPEN_SCREEN_ASSIST = "com.yilian.orchestra.OPEN_SCREEN_ASSIST"

private val mainTabs = listOf(
    "助手" to R.drawable.ic_nav_chat, "今日" to R.drawable.ic_nav_goal,
    "事务" to R.drawable.ic_nav_inbox, "生活" to R.drawable.ic_nav_life,
)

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

private val orchestraNight = darkColorScheme(
    primary = Color(0xFFB8F4D8),
    onPrimary = Color(0xFF12372B),
    primaryContainer = Color(0xFF2A4238),
    onPrimaryContainer = Color(0xFFD8F7E8),
    secondary = Color(0xFF9EDBC4),
    background = Color(0xFF10191C),
    onBackground = Color(0xFFF4FAFC),
    surface = Color(0xFF192826),
    onSurface = Color(0xFFF4FAFC),
    surfaceVariant = Color(0xFF21332E),
    onSurfaceVariant = Color(0xFFA5B8B1),
    outline = Color(0xFF6E8E83),
    error = Color(0xFFFFB7A2),
)

class MainActivity : ComponentActivity() {
    private var taskBridgeShare by mutableStateOf<TaskBridgeShare?>(null)
    private var incomingMirrorText by mutableStateOf<String?>(null)
    private var incomingScreenImage by mutableStateOf<ScreenImageSelection?>(null)
    private var entryPage by mutableStateOf<String?>(null)
    private var dailyShare by mutableStateOf<DailyShare?>(null)
    private var dailyTarget by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val model = ViewModelProvider(this)[OrchestraViewModel::class.java]
        if (savedInstanceState == null) acceptIntent(intent)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) orchestraNight else orchestraColors) {
                OrchestraApp(model, taskBridgeShare, incomingMirrorText, incomingScreenImage, entryPage, dailyShare, dailyTarget,
                    { taskBridgeShare = null }, { incomingMirrorText = null }, { incomingScreenImage = null },
                    { entryPage = null; dailyTarget = null }, { dailyShare = null })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        LifeCollectionWorker.requestForeground(applicationContext)
        lifecycleScope.launch { restoreDailyReminders(applicationContext) }
    }

    private fun acceptIntent(intent: Intent) {
        when (intent.action) {
            OPEN_ASSISTANT, Intent.ACTION_ASSIST -> entryPage = "助手"
            OPEN_TASK_BRIDGE -> entryPage = "涟桥"
            OPEN_LIFE_TWIN -> entryPage = "生活"
            OPEN_SCREEN_ASSIST -> entryPage = "屏幕辅助"
            OPEN_DAILY_TASK -> {
                dailyTarget = intent.data?.takeIf { it.scheme == "orchestra" && it.authority == "daily-task" }?.lastPathSegment
                entryPage = if (dailyTarget == null) "事务收件箱" else "履约详情"
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = dailyShareUris(intent)
                if (uris.isNotEmpty()) { dailyShare = DailyShare(uris); entryPage = "事务收件箱" }
            }
            Intent.ACTION_SEND -> {
                if (intent.type?.startsWith("image/", ignoreCase = true) == true) {
                    incomingScreenImage = screenImageFromShare(intent)
                    return
                }
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                val hasStream = intent.hasExtra(Intent.EXTRA_STREAM) || intent.clipData?.getItemAt(0)?.uri != null
                if (intent.type == "text/plain" && !text.isNullOrBlank() && !hasStream) {
                    incomingMirrorText = text
                } else {
                    val uris = dailyShareUris(intent)
                    lifecycleScope.launch {
                        val bridge = readTaskBridgeShare(this@MainActivity, intent)
                        if (bridge.clue != null) taskBridgeShare = bridge
                        else if (uris.isNotEmpty()) {
                            dailyShare = DailyShare(uris)
                            entryPage = "事务收件箱"
                        } else taskBridgeShare = bridge
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun OrchestraApp(
    model: OrchestraViewModel,
    taskBridgeShare: TaskBridgeShare?,
    incomingMirrorText: String?,
    incomingScreenImage: ScreenImageSelection?,
    entryPage: String?,
    incomingDailyShare: DailyShare?,
    dailyTarget: String?,
    consumeTaskBridgeShare: () -> Unit,
    consumeMirrorText: () -> Unit,
    consumeScreenImage: () -> Unit,
    consumeEntryPage: () -> Unit,
    consumeDailyShare: () -> Unit,
) {
    val context = LocalContext.current
    val state by model.state.collectAsStateWithLifecycle()
    val detail = state.detail
    var page by rememberSaveable { mutableStateOf("助手") }
    var beforeFeature by rememberSaveable { mutableStateOf("助手") }
    var beforeScreenAssist by rememberSaveable { mutableStateOf("助手") }
    var beforeDaily by rememberSaveable { mutableStateOf("助手") }
    var beforeObligation by rememberSaveable { mutableStateOf("今日") }
    var beforeModel by rememberSaveable { mutableStateOf("账号") }
    var mirrorDraft by remember { mutableStateOf<String?>(null) }
    var screenDraft by remember { mutableStateOf<String?>(null) }
    var lifeDraft by remember { mutableStateOf<LifeDraft?>(null) }
    var lifeBridgeShare by remember { mutableStateOf<TaskBridgeShare?>(null) }
    var bridgeTaskId by rememberSaveable(state.session?.userId) { mutableStateOf<String?>(null) }
    var lifeKnowledgeId by rememberSaveable { mutableStateOf<String?>(null) }
    var localDailyShare by remember { mutableStateOf<DailyShare?>(null) }
    var dailySources by rememberSaveable { mutableStateOf(false) }
    var activeDailyTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var moreOpen by remember { mutableStateOf(false) }
    val notificationProfile = assistantProfile(state.session)
    var activeObligationId by rememberSaveable(notificationProfile) { mutableStateOf<String?>(null) }
    var selectedObligationId by rememberSaveable(notificationProfile) { mutableStateOf<String?>(null) }
    var notificationOriginalsOpen by rememberSaveable(notificationProfile) { mutableStateOf(false) }
    val featureOpen = page !in setOf("助手", "今日", "事务收件箱", "生活")
    fun openFeature(target: String) {
        moreOpen = false
        if (page != target) {
            if (!featureOpen) beforeFeature = page
            page = target
        }
    }
    fun openDaily(showSources: Boolean = false) {
        if (page != "事务收件箱") beforeDaily = page
        dailySources = showSources
        activeDailyTarget = null
        page = "事务收件箱"
    }
    fun openObligation(id: String) {
        if (page != "履约详情") beforeObligation = page
        selectedObligationId = id
        page = "履约详情"
    }
    fun openAssistant(obligationId: String? = null) {
        activeObligationId = obligationId
        page = "助手"
    }
    if (notificationOriginalsOpen) {
        NotificationOriginalsDialog(notificationProfile, NotificationOriginalRequest(),
            openSources = { openDaily(showSources = true) }, onDismiss = { notificationOriginalsOpen = false })
    }
    fun openAccount() {
        openFeature("账号")
    }
    fun openBridgeTask(taskId: String) {
        bridgeTaskId = taskId
        openFeature("涟桥")
    }
    fun openScreenAssist() {
        if (page != "屏幕辅助") {
            beforeScreenAssist = page
            page = "屏幕辅助"
        }
    }
    fun closeFeature() {
        page = when (page) {
            "个人模型" -> beforeModel
            "屏幕辅助" -> beforeScreenAssist
            "事务收件箱" -> beforeDaily
            "履约详情" -> beforeObligation
            else -> beforeFeature
        }
    }
    val pages = rememberSaveableStateHolder()
    val messages = remember { SnackbarHostState() }
    LaunchedEffect(state.message) { state.message?.let { messages.showSnackbar(it); model.clearMessage() } }
    LaunchedEffect(taskBridgeShare?.id) {
        if (taskBridgeShare != null) {
            model.leaveGoal()
            page = "涟桥"
        }
    }
    LaunchedEffect(entryPage, dailyTarget) {
        if (entryPage != null) {
            model.leaveGoal()
            when (entryPage) {
                "履约详情" -> {
                    val target = dailyTarget?.let { OrchestraSync.get(context).assistantDao.find(it) }
                        ?.takeIf { it.profile == notificationProfile }
                    if (target != null && target.type in setOf("task", "agenda")) openObligation(target.id)
                    else {
                        openDaily()
                        activeDailyTarget = target?.id
                    }
                }
                "事务收件箱" -> openDaily()
                "助手" -> openAssistant()
                else -> page = entryPage
            }
            consumeEntryPage()
        }
    }
    LaunchedEffect(incomingScreenImage?.id) {
        if (incomingScreenImage != null) {
            model.leaveGoal()
            openScreenAssist()
        }
    }
    BackHandler(detail != null || featureOpen || page == "事务收件箱") {
        if (detail != null) model.leaveGoal() else closeFeature()
    }

    val assistantOpen = page == "助手" && detail == null
    val typingInAssistant = assistantOpen && WindowInsets.isImeVisible
    Scaffold(
        modifier = if (assistantOpen) Modifier.imePadding() else Modifier,
        topBar = {
            TopAppBar(
                title = {
                    val title = when {
                        detail != null -> "目标详情"
                        page == "生活" -> "生活孪生"
                        page == "事务收件箱" || page == "今日" -> page
                        featureOpen -> page
                        else -> "忆涟·万象序"
                    }
                    Text(title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                navigationIcon = {
                    if (detail != null) TextButton(onClick = model::leaveGoal) { Text("返回") }
                    else if (featureOpen) TextButton(onClick = ::closeFeature) { Text("返回") }
                },
                actions = {
                    if (state.session != null && page == "目标") {
                        TextButton(onClick = model::refresh, enabled = !state.busy) { Text("刷新") }
                    }
                    if (detail == null && page in setOf("计划", "履约", "干预中心", "履约详情")) {
                        val targetId = selectedObligationId.takeIf { page == "履约详情" }
                        TextButton(onClick = { openAssistant(targetId) }) { Text("助手") }
                    }
                    if (detail == null && !featureOpen) {
                        Box {
                            TextButton(onClick = { moreOpen = true }) { Text("更多") }
                            DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                                if (page == "助手") DropdownMenuItem(text = { Text("通知原文") }, onClick = {
                                    moreOpen = false
                                    notificationOriginalsOpen = true
                                })
                                for (name in listOf("知涟", "言涟", "目标", "工具计划", "流程", "涟桥")) {
                                    DropdownMenuItem(text = { Text(name) }, onClick = { openFeature(name) })
                                }
                                HorizontalDivider()
                                for (name in listOf("本机", "权限中心", "账号", "服务与版本")) {
                                    DropdownMenuItem(text = { Text(name) }, onClick = { openFeature(name) })
                                }
                            }
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(messages) },
        bottomBar = {
            if (detail == null && !featureOpen && !typingInAssistant) NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                for ((tab, icon) in mainTabs) {
                    val destination = if (tab == "事务") "事务收件箱" else tab
                    NavigationBarItem(
                        selected = page == destination,
                        onClick = {
                            if (page != destination) {
                                when (tab) {
                                    "事务" -> openDaily()
                                    "助手" -> openAssistant()
                                    else -> page = destination
                                }
                            }
                        },
                        icon = { Icon(painterResource(icon), contentDescription = null) },
                        label = { Text(tab) },
                        colors = NavigationBarItemDefaults.colors(
                            indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            selectedTextColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).consumeWindowInsets(padding)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                detail != null -> GoalDetail(detail, state, model)
                page == "助手" -> pages.SaveableStateProvider("assistant:${assistantProfile(state.session)}") {
                    AssistantPane(model, openFabric = { openFeature("流程") }, openCinemaLive = { openFeature("影院场次") },
                        openScreenAssist = ::openScreenAssist, openBridge = ::openBridgeTask, openDaily = { openDaily() },
                        openNotificationSources = { openDaily(showSources = true) },
                        openConnection = { openFeature("服务与版本") }, openAccount = ::openAccount, screenDraft = screenDraft,
                        consumeScreenDraft = { screenDraft = null }, obligationId = activeObligationId, openObligation = ::openObligation)
                }
                page in setOf("今日", "计划", "履约") -> ObligationHome(
                    state.session, page, openPlan = { openFeature("计划") }, openFulfillment = { openFeature("履约") },
                    openIntervention = { openFeature("干预中心") }, openIntake = { openDaily() }, openObligation = ::openObligation,
                )
                page == "履约详情" -> selectedObligationId?.let { id ->
                    ObligationPane(state.session, id, onAssistant = { entry -> openAssistant(entry.id) })
                } ?: Panel { Hint("当前档案暂无已选中的义务。") }
                page == "干预中心" -> ObligationInterventionPane(state.session)
                page == "流程" -> FabricPane(state.session, state.busyWindow)
                page == "工具计划" -> AssistantPlansPane(state.session, ::openAccount, ::openBridgeTask, { page = "流程" })
                page == "服务与版本" -> ServiceStatusPane()
                page == "本机" -> LocalSchedule(state, model)
                page == "生活" -> pages.SaveableStateProvider("life-twin") {
                    LifeTwinPane(state.session, lifeDraft, { lifeDraft = null }, open = { feature ->
                        beforeFeature = page
                        page = when (feature) {
                            LifeDestination.KNOWLEDGE -> "知涟"
                            LifeDestination.CHOICES -> "影院场次"
                            LifeDestination.MICRO -> "微涟"
                            LifeDestination.SOCIAL -> "言涟"
                            LifeDestination.FABRIC -> "流程"
                            LifeDestination.BRIDGE -> "涟桥"
                            LifeDestination.MODEL -> { beforeModel = "生活"; "个人模型" }
                            LifeDestination.SCREEN -> "屏幕辅助"
                        }
                        if (feature == LifeDestination.SCREEN) beforeScreenAssist = "生活"
                    }, openBridge = { clue, eventId ->
                        lifeBridgeShare = TaskBridgeShare(java.util.UUID.randomUUID().toString(), clue, null, lifeEventId = eventId)
                        page = "涟桥"
                    }, openKnowledge = { topic ->
                        beforeFeature = "生活"
                        lifeKnowledgeId = topic
                        page = "知涟"
                    })
                }
                page == "涟桥" -> pages.SaveableStateProvider("task-bridge") {
                    TaskBridgePane(state.session, state.busy, taskBridgeShare ?: lifeBridgeShare,
                        { if (taskBridgeShare != null) consumeTaskBridgeShare() else lifeBridgeShare = null },
                        ::openAccount, model::adoptSession, model::queueTaskBridgeLookup, requestedTaskId = bridgeTaskId)
                }
                page == "账号" -> AccountPane(state.session, model) { beforeModel = "账号"; page = "个人模型" }
                page == "权限中心" -> PermissionCenter(::openScreenAssist, { openDaily(showSources = true) }) { page = "生活" }
                page == "事务收件箱" -> DailyInboxPane(state.session, incomingDailyShare ?: localDailyShare,
                    { localDailyShare = null; consumeDailyShare() }, activeDailyTarget, dailySources, openObligation = ::openObligation)
                page == "个人模型" -> PersonalModelPane(state.session)
                page == "微涟" -> MicroRipplePane(state.session, ::closeFeature)
                page == "屏幕辅助" -> ScreenAssistPane(
                    incomingScreenImage, consumeScreenImage,
                    fillDraft = { approved -> screenDraft = approved; page = "助手" },
                    lifeDraft = { approved -> lifeDraft = LifeDraft(LifeSource.SCREEN_OCR, approved); page = "生活" },
                    dailyDraft = { approved -> localDailyShare = DailyShare(text = approved, provenance = "USER_CONFIRMED_OCR"); openDaily() },
                    reviewSchedule = { document -> localDailyShare = DailyShare(document = document); openDaily() },
                )
                page == "知涟" -> pages.SaveableStateProvider("knowledge") {
                    LifeAtlasPane(state.session, lifeKnowledgeId) { lifeKnowledgeId = null }
                }
                page == "言涟" -> SocialMirrorPane(mirrorDraft) { mirrorDraft = null }
                page == "影院场次" -> pages.SaveableStateProvider("cinema-live") {
                    CinemaLivePane(state.session, fromLifeTwin = beforeFeature == "生活", openKnowledge = {
                        lifeKnowledgeId = null
                        page = "知涟"
                    })
                }
                else -> GoalsHome(state, model, ::openAccount)
            }
        }
    }
    if (incomingMirrorText != null) AlertDialog(
        onDismissRequest = consumeMirrorText,
        title = { Text("使用共享文本") },
        text = { Text("可以在本机整理事务，或在言涟编辑表达。") },
        confirmButton = {
            TextButton(onClick = {
                localDailyShare = DailyShare(text = incomingMirrorText)
                consumeMirrorText()
                model.leaveGoal()
                openDaily()
            }) { Text("整理为事务") }
        },
        dismissButton = {
            TextButton(onClick = {
                if (!featureOpen) beforeFeature = page
                mirrorDraft = incomingMirrorText
                consumeMirrorText()
                model.leaveGoal()
                page = "言涟"
            }) { Text("打开言涟") }
        },
    )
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
