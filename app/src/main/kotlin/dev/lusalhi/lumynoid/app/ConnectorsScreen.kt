package dev.lusalhi.lumynoid.app

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lusalhi.lumynoid.app.connector.ConnectProblem
import dev.lusalhi.lumynoid.app.connector.ConnectState
import dev.lusalhi.lumynoid.app.connector.Connector
import dev.lusalhi.lumynoid.app.connector.ConnectorAccess
import dev.lusalhi.lumynoid.app.connector.ConnectorAuth
import dev.lusalhi.lumynoid.app.connector.ConnectorDraft
import dev.lusalhi.lumynoid.app.connector.ConnectorGroup
import dev.lusalhi.lumynoid.app.connector.ConnectorService
import dev.lusalhi.lumynoid.app.connector.SignInReturn
import dev.lusalhi.lumynoid.app.connector.customDraft
import dev.lusalhi.lumynoid.app.connector.draft

/** What the Connectors screen can do (AD-38); the view model does it. */
internal class ConnectorActions(
    val connect: (ConnectorDraft) -> Unit,
    val signInAgain: (Connector) -> Unit,
    val setEnabled: (id: String, enabled: Boolean) -> Unit,
    val setAccess: (id: String, group: ConnectorGroup, access: ConnectorAccess) -> Unit,
    val disconnect: (id: String) -> Unit,
    /** The page of a connector is open, so its tools should be current. */
    val refresh: (id: String) -> Unit,
    val clearState: () -> Unit,
)

/** The form's page; a connector's page is its id, which never has this character. */
private const val CUSTOM_PAGE = "+"

/**
 * The services the agent can use (AD-38): the connected ones, the ones the app knows, and a link of the user's own. A connected
 * one opens a page with what Lumy may do there. [connectors] null means they are not read yet.
 */
@Composable
internal fun ConnectorsScreen(connectors: List<Connector>?, state: ConnectState?, actions: ConnectorActions, onBack: () -> Unit) {
    // Null is the list, "+" the form (with an id after it for a service or a connector that needs a token), anything else a connector.
    var page by rememberSaveable { mutableStateOf<String?>(null) }
    val open = page
    val connector = connectors?.firstOrNull { it.id == open }
    LaunchedEffect(state, open) {
        // The form's connection is made: show it in the list, where it now stands under Connected.
        if (state?.phase == ConnectState.Phase.CONNECTED && open?.startsWith(CUSTOM_PAGE) == true) page = null
    }
    val toList = {
        actions.clearState()
        page = null
    }
    val shown = when {
        open == null -> ""
        open.startsWith(CUSTOM_PAGE) -> open
        // Disconnected, here or by another way: its page has nothing to show.
        connector == null -> ""
        else -> open
    }
    AnimatedContent(
        targetState = shown,
        transitionSpec = { depthTransition(if (initialState.isEmpty()) 0 else 1, if (targetState.isEmpty()) 0 else 1) },
        label = "connectors-page",
    ) { current ->
        Box(Modifier.fillMaxSize().background(LumynoidTheme.colors.bg)) {
            when {
                current.isEmpty() -> ConnectorList(
                    connectors, state, actions,
                    onOpen = { page = it },
                    onCustom = { service ->
                        actions.clearState()
                        page = CUSTOM_PAGE + service?.id.orEmpty()
                    },
                    onBack = {
                        actions.clearState()
                        onBack()
                    },
                )
                current.startsWith(CUSTOM_PAGE) -> CustomConnectorForm(
                    current.removePrefix(CUSTOM_PAGE), connectors.orEmpty(), state, actions.connect, onBack = toList,
                )
                else -> {
                    // The last known one, so the page keeps its content while it slides away.
                    var last by remember { mutableStateOf(connector) }
                    if (connector != null && connector.id == current) last = connector
                    last?.let { shownConnector ->
                        ConnectorPage(
                            shownConnector, state, actions,
                            onSignIn = {
                                if (shownConnector.auth == ConnectorAuth.TOKEN) {
                                    // The service refused the pasted token, so the user has to paste another one.
                                    actions.clearState()
                                    page = CUSTOM_PAGE + shownConnector.id
                                } else {
                                    actions.signInAgain(shownConnector)
                                }
                            },
                            onBack = toList,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectorList(
    connectors: List<Connector>?,
    state: ConnectState?,
    actions: ConnectorActions,
    onOpen: (String) -> Unit,
    onCustom: (ConnectorService?) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        LumynoidScreenHeader(
            title = stringResource(R.string.connectors_title),
            backDescription = stringResource(R.string.conversations_back),
            onBack = onBack,
        )
        // Without the list the Add section would offer what may be connected already.
        if (connectors == null) return@Column
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            if (connectors.isEmpty()) {
                Text(
                    stringResource(R.string.connectors_intro),
                    Modifier.padding(horizontal = 20.dp).padding(bottom = 8.dp),
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp), color = LumynoidTheme.colors.text2,
                )
            } else {
                ConnectorGroupLabel(R.string.connectors_connected)
                for (connector in connectors) {
                    ConnectorRow(
                        connector.name, connectorSummary(connector), onClick = { onOpen(connector.id) },
                        warning = connector.needsSignIn,
                    ) { Chevron() }
                }
            }
            val left = ConnectorService.entries.filter { service -> connectors.none { it.id == service.id } }
            if (left.isNotEmpty()) ConnectorGroupLabel(R.string.connectors_add)
            for (service in left) {
                val own = state?.takeIf { it.id == service.id && !service.needsToken }
                ConnectorRow(service.label, stringResource(service.summary), onClick = null) {
                    if (own?.busy == true) {
                        WorkingPill(R.string.connector_connecting)
                    } else {
                        SmallPill(
                            stringResource(R.string.connector_connect),
                            onClick = { if (service.needsToken) onCustom(service) else actions.connect(service.draft()) },
                            // One connection is made at a time.
                            enabled = state?.busy != true,
                        )
                    }
                }
                ConnectNote(own, Modifier.padding(start = 70.dp, end = 20.dp, bottom = 10.dp))
            }
            HorizontalDivider(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = LumynoidTheme.colors.border)
            ConnectorRow(
                stringResource(R.string.connector_custom), stringResource(R.string.connector_custom_detail),
                // One connection is made at a time, and its end would close the form.
                onClick = if (state?.busy == true) null else ({ onCustom(null) }),
                icon = R.drawable.ic_lucide_link,
            ) { Chevron() }
        }
    }
}

/** "Notion, Linear" for the places that lead here, or what there is to connect while nothing is. */
@Composable
internal fun connectorNames(names: List<String>): String =
    if (names.isEmpty()) stringResource(R.string.connectors_none) else names.joinToString(", ")

@Composable
private fun ConnectorGroupLabel(@StringRes text: Int) =
    GroupLabel(stringResource(text), Modifier.padding(horizontal = 20.dp).padding(top = 12.dp, bottom = 4.dp))

@Composable
private fun Chevron() =
    LucideIcon(R.drawable.ic_lucide_chevron_right, contentDescription = null, size = 16.dp, tint = LumynoidTheme.colors.text3)

@Composable
private fun WorkingPill(@StringRes text: Int) {
    Row(
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Spinner(14.dp, LumynoidTheme.colors.text2)
        Text(stringResource(text), style = MaterialTheme.typography.labelMedium, color = LumynoidTheme.colors.text2)
    }
}

/** What is there to know about a connected service: what it is for, or what keeps it from working. */
@Composable
private fun connectorSummary(connector: Connector): String = when {
    connector.needsSignIn -> stringResource(R.string.connector_sign_in_again)
    !connector.enabled -> stringResource(R.string.settings_off)
    else -> connector.service?.let { stringResource(it.summary) } ?: connector.url.substringAfter("://")
}

@Composable
private fun ConnectorRow(
    name: String,
    detail: String,
    onClick: (() -> Unit)?,
    icon: Int? = null,
    warning: Boolean = false,
    trailing: @Composable () -> Unit,
) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (icon == null) LetterTile(name) else Tile(36.dp) { LucideIcon(icon, contentDescription = null, size = 17.dp, tint = colors.text) }
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                detail, style = MaterialTheme.typography.bodySmall, color = if (warning) colors.error else colors.text3,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        trailing()
    }
}

/** A service's mark: its first letter. The app has no right to the services' own logos. */
@Composable
internal fun LetterTile(name: String, size: Dp = 36.dp) {
    val letter = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"
    // A mark, not text: it keeps its size in the tile whatever the phone's font size is.
    val text = with(LocalDensity.current) { (size * 0.42f).toSp() }
    Tile(size) {
        Text(
            letter,
            // The name stands next to it.
            Modifier.clearAndSetSemantics {},
            fontSize = text, lineHeight = text, fontWeight = FontWeight.SemiBold,
            color = LumynoidTheme.colors.text,
        )
    }
}

@Composable
private fun Tile(size: Dp, content: @Composable () -> Unit) {
    val colors = LumynoidTheme.colors
    val small = size < 30.dp
    val shape = RoundedCornerShape(if (small) 6.dp else 10.dp)
    Box(
        Modifier.size(size).background(if (small) colors.bg else colors.fill, shape).border(1.dp, colors.border, shape),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** What the user has to know about a connection that is being made or has failed. Nothing for one that is simply under way. */
@Composable
private fun ConnectNote(state: ConnectState?, modifier: Modifier = Modifier) {
    val colors = LumynoidTheme.colors
    when (state?.phase) {
        ConnectState.Phase.IN_BROWSER -> Text(
            stringResource(R.string.connector_in_browser, state.name),
            modifier, style = MaterialTheme.typography.bodySmall, color = colors.text2,
        )
        ConnectState.Phase.FAILED -> Column(modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(
                stringResource((state.problem ?: ConnectProblem.SIGN_IN_FAILED).textRes(), state.name),
                style = MaterialTheme.typography.bodySmall, color = colors.error,
            )
            // The service's own words help whoever has to find out why.
            state.detail?.takeIf { it.isNotBlank() }?.let {
                Text(stringResource(R.string.connect_detail, it), style = MaterialTheme.typography.bodySmall, color = colors.text3)
            }
        }
        else -> Unit
    }
}

@StringRes
internal fun ConnectProblem.textRes(): Int = when (this) {
    ConnectProblem.OFFLINE -> R.string.connect_offline
    ConnectProblem.NOT_A_SERVER -> R.string.connect_not_a_server
    ConnectProblem.APP_NOT_ACCEPTED -> R.string.connect_app_not_accepted
    ConnectProblem.DECLINED -> R.string.connect_declined
    ConnectProblem.BAD_TOKEN -> R.string.connect_bad_token
    ConnectProblem.SIGN_IN_FAILED -> R.string.connect_sign_in_failed
    ConnectProblem.SIGN_IN_OVER -> R.string.connect_sign_in_over
    ConnectProblem.NO_BROWSER -> R.string.connect_no_browser
    ConnectProblem.NOT_SAVED -> R.string.connect_not_saved
}

@StringRes
private fun ConnectorGroup.labelRes(): Int = when (this) {
    ConnectorGroup.READ -> R.string.connector_group_read
    ConnectorGroup.CHANGE -> R.string.connector_group_change
    ConnectorGroup.DELETE -> R.string.connector_group_delete
}

@StringRes
private fun ConnectorAccess.labelRes(): Int = when (this) {
    ConnectorAccess.ALLOW -> R.string.connector_allow
    ConnectorAccess.ASK -> R.string.connector_ask
    ConnectorAccess.BLOCK -> R.string.connector_block
}

/** One connector: on or off, what Lumy may do there without asking, and the way out. */
@Composable
private fun ConnectorPage(
    connector: Connector,
    state: ConnectState?,
    actions: ConnectorActions,
    onSignIn: () -> Unit,
    onBack: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    var disconnecting by remember { mutableStateOf(false) }
    val own = state?.takeIf { it.id == connector.id }
    LaunchedEffect(connector.id) { actions.refresh(connector.id) }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        LumynoidScreenHeader(connector.name, stringResource(R.string.connectors_back), onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                LetterTile(connector.name)
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(
                            when {
                                connector.needsSignIn -> R.string.connector_sign_in_again
                                connector.enabled -> R.string.connector_connected
                                else -> R.string.settings_off
                            },
                        ),
                        style = MaterialTheme.typography.titleMedium, color = if (connector.needsSignIn) colors.error else colors.text,
                    )
                    Text(
                        connector.url.substringAfter("://"), style = MaterialTheme.typography.bodySmall, color = colors.text3,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                LumynoidSwitch(
                    connector.enabled, { actions.setEnabled(connector.id, it) },
                    contentDescription = stringResource(R.string.connector_use, connector.name),
                )
            }
            if (connector.needsSignIn || own != null && own.phase != ConnectState.Phase.CONNECTED) {
                Column(Modifier.padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (own?.busy == true) {
                        WorkingPill(R.string.connector_connecting)
                    } else {
                        PrimaryButton(
                            stringResource(R.string.connector_sign_in), onSignIn, Modifier.fillMaxWidth(),
                            enabled = state?.busy != true,
                        )
                    }
                    ConnectNote(own)
                }
            }
            HorizontalDivider(color = colors.border)
            for (group in ConnectorGroup.entries) {
                val tools = connector.tools.filter { it.group == group }
                // A choice for tools the service does not have would only confuse.
                if (tools.isEmpty()) continue
                Text(
                    stringResource(group.labelRes()), Modifier.padding(top = 20.dp),
                    style = MaterialTheme.typography.titleMedium, color = colors.text,
                )
                Text(
                    tools.joinToString(", ") { it.title }, Modifier.padding(top = 2.dp, bottom = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = colors.text3, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                LumynoidSegmented(
                    options = ConnectorAccess.entries, selected = connector.permissions.of(group), label = { stringResource(it.labelRes()) },
                    onSelect = { actions.setAccess(connector.id, group, it) }, role = Role.RadioButton,
                )
            }
            Text(
                stringResource(R.string.connector_privacy), Modifier.padding(vertical = 24.dp),
                style = MaterialTheme.typography.bodySmall, color = colors.text3,
            )
        }
        Box(
            Modifier
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .fillMaxWidth()
                .cardButton(RoundedCornerShape(24.dp), colors.borderStrong) { disconnecting = true }
                .padding(vertical = 13.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(R.string.connector_disconnect), style = MaterialTheme.typography.labelLarge,
                color = colors.error, textAlign = TextAlign.Center,
            )
        }
    }
    if (disconnecting) {
        ConfirmSheet(
            title = stringResource(R.string.connector_disconnect_title, connector.name),
            body = stringResource(R.string.connector_disconnect_body, connector.name),
            confirm = stringResource(R.string.connector_disconnect),
            canConfirm = true,
            icon = R.drawable.ic_lucide_plug,
            onConfirm = { disconnecting = false; actions.disconnect(connector.id) },
            onDismiss = { disconnecting = false },
        )
    }
}

/** A link of the user's own, or the token that the service or the connector with [id] needs. */
@Composable
private fun CustomConnectorForm(
    id: String,
    connectors: List<Connector>,
    state: ConnectState?,
    onConnect: (ConnectorDraft) -> Unit,
    onBack: () -> Unit,
) {
    val colors = LumynoidTheme.colors
    val service = ConnectorService.entries.firstOrNull { it.id == id }
    val connector = connectors.firstOrNull { it.id == id }
    var link by rememberSaveable { mutableStateOf(connector?.url ?: service?.url.orEmpty()) }
    var name by rememberSaveable { mutableStateOf(connector?.name.orEmpty()) }
    var clientId by rememberSaveable { mutableStateOf("") }
    var more by rememberSaveable { mutableStateOf(false) }
    // Never in the saved state: Android writes that to disk.
    var token by remember { mutableStateOf("") }
    var clientSecret by remember { mutableStateOf("") }
    var badLink by remember { mutableStateOf(false) }
    val busy = state?.busy == true
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        LumynoidScreenHeader(
            title = connector?.name ?: service?.label ?: stringResource(R.string.connector_custom),
            backDescription = stringResource(R.string.connectors_back),
            onBack = onBack,
        )
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                stringResource(if (service == null) R.string.connector_custom_intro else R.string.connector_zapier_intro),
                style = MaterialTheme.typography.bodyMedium, color = colors.text2,
            )
            OnboardingField(
                label = stringResource(R.string.connector_link), value = link,
                onValueChange = { link = it; badLink = false },
                placeholder = "https://", mono = true,
                errorText = if (badLink) stringResource(R.string.connector_link_invalid) else null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), enabled = !busy,
            )
            if (service == null) {
                OnboardingField(
                    label = stringResource(R.string.connector_name), value = name, onValueChange = { name = it }, enabled = !busy,
                )
            }
            OnboardingField(
                label = stringResource(if (service == null) R.string.connector_token_optional else R.string.connector_token),
                value = token, onValueChange = { token = it }, mono = true, visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), enabled = !busy,
            )
            if (service == null) {
                DetailsToggleRow(more) { more = !more }
                ExpandableSection(more) {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        // Selectable: the user has to paste the address at the service.
                        SelectionContainer {
                            Text(
                                stringResource(R.string.connector_client_hint, SignInReturn.OWN_APP_REDIRECT),
                                style = MaterialTheme.typography.bodySmall, color = colors.text3,
                            )
                        }
                        OnboardingField(
                            label = stringResource(R.string.connector_client_id), value = clientId, onValueChange = { clientId = it },
                            mono = true, enabled = !busy,
                        )
                        OnboardingField(
                            label = stringResource(R.string.connector_client_secret), value = clientSecret,
                            onValueChange = { clientSecret = it }, mono = true, visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), enabled = !busy,
                        )
                    }
                }
            }
            ConnectNote(state)
            if (busy) {
                WorkingPill(R.string.connector_connecting)
            } else {
                PrimaryButton(
                    stringResource(R.string.connector_connect), modifier = Modifier.fillMaxWidth(),
                    enabled = link.isNotBlank() && (service == null || token.isNotBlank()),
                    onClick = {
                        val draft = customDraft(link, name, token, clientId, clientSecret, connectors, service)
                        badLink = draft == null
                        draft?.let(onConnect)
                    },
                )
            }
        }
    }
}

@Composable
private fun DetailsToggleRow(expanded: Boolean, onToggle: () -> Unit) {
    val colors = LumynoidTheme.colors
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggle).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.connector_more), style = MaterialTheme.typography.labelLarge, color = colors.text2)
        Spacer(Modifier.weight(1f))
        ExpandChevron(expanded, size = 16.dp, tint = colors.text3)
    }
}
