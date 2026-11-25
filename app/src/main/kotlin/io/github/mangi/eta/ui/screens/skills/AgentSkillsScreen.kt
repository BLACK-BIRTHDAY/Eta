package io.github.mangi.eta.ui.screens.skills

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SecureTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.glassOverlayTextFieldColors
import io.github.mangi.eta.ui.components.rememberDraftTextFieldState
import io.github.mangi.eta.ui.model.AgentSkillsAction
import io.github.mangi.eta.ui.model.AgentSkillsUiState
import io.github.mangi.eta.ui.model.SkillItemUi
import io.github.mangi.eta.ui.model.SkillUpdateCandidateUi
import io.github.mangi.eta.ui.model.canDeleteUserSkill
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun AgentSkillsScreen(
    state: AgentSkillsUiState,
    onAction: (AgentSkillsAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val githubToken by remember { SettingsDataStore.githubTokenFlow() }.collectAsStateWithLifecycle(initialValue = null)
    var showTokenDialog by remember { mutableStateOf(false) }
    var editingToken by remember { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<SkillItemUi?>(null) }
    var retainedDeleteTarget by remember { mutableStateOf<SkillItemUi?>(null) }
    if (deleteTarget != null) retainedDeleteTarget = deleteTarget
    var retainedReplacement by remember { mutableStateOf(state.replacement) }
    if (state.replacement != null) retainedReplacement = state.replacement
    var retainedPendingUpdates by remember { mutableStateOf<List<SkillUpdateCandidateUi>>(emptyList()) }
    if (state.pendingUpdates.isNotEmpty()) retainedPendingUpdates = state.pendingUpdates
    var retainedNotice by remember { mutableStateOf(state.notice) }
    if (state.notice != null) retainedNotice = state.notice
    val operationPending =
        state.isImporting || state.isCheckingUpdates || state.isUpdatingSkills || state.busySkillId != null

    val zipPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) onAction(AgentSkillsAction.ImportZip(uri.toString()))
    }
    val openZipPicker = {
        zipPicker.launch(
            arrayOf(
                "application/zip",
                "application/x-zip-compressed",
                "application/octet-stream",
            ),
        )
    }

    val installed = state.skills.filter { it.installed }
    val builtinInstalled = installed.filter { it.source == "builtin" }
    val userInstalled = installed.filter { it.canDeleteUserSkill }
    val removed = state.skills.filter { !it.installed }

    ScaffoldPage(
        title = stringResource(R.string.route_skills),
        onBack = { onAction(AgentSkillsAction.NavigateBack) },
        modifier = modifier,
        overlay = {
            val overlayBackdrop = currentGlassOverlayBackdrop()

            val activeReplacement = state.replacement ?: retainedReplacement
            GlassDialog(
                show = state.replacement != null,
                backdrop = overlayBackdrop,
                title = stringResource(R.string.ui_replace_user_skills_250e98),
                summary = activeReplacement?.let { replacement ->
                    stringResource(R.string.skills_replace_summary, replacement.name, replacement.id)
                },
                onDismissRequest = { onAction(AgentSkillsAction.CancelZipReplacement) },
                onDismissFinished = { if (state.replacement == null) retainedReplacement = null },
            ) {
                DialogActions(
                    confirmText = stringResource(R.string.skills_replace),
                    confirmEnabled = !operationPending && activeReplacement != null,
                    onCancel = { onAction(AgentSkillsAction.CancelZipReplacement) },
                    onConfirm = { onAction(AgentSkillsAction.ConfirmZipReplacement) },
                )
            }

            val activeUpdates = state.pendingUpdates.ifEmpty { retainedPendingUpdates }
            val updateIntro = stringResource(R.string.skills_update_confirm_intro)
            val updateLocalWarning = stringResource(R.string.skills_update_local_modified_warning)
            val updateSummary = remember(activeUpdates, updateIntro, updateLocalWarning) {
                buildString {
                    append(updateIntro)
                    append('\n')
                    activeUpdates.forEach { candidate ->
                        val oldSha = candidate.currentCommitSha.take(7)
                        val newSha = candidate.remoteCommitSha.take(7)
                        append("\n• ${candidate.name} (${candidate.repository}): $oldSha → $newSha")
                    }
                    if (activeUpdates.any { it.isLocallyModified }) {
                        append("\n\n")
                        append(updateLocalWarning)
                    }
                }
            }
            GlassDialog(
                show = state.pendingUpdates.isNotEmpty(),
                backdrop = overlayBackdrop,
                title = stringResource(R.string.skills_update_confirm_title),
                summary = if (activeUpdates.isNotEmpty()) updateSummary else null,
                onDismissRequest = { onAction(AgentSkillsAction.CancelSkillUpdates) },
                onDismissFinished = { if (state.pendingUpdates.isEmpty()) retainedPendingUpdates = emptyList() },
            ) {
                DialogActions(
                    confirmText = stringResource(R.string.skills_update_confirm_action),
                    confirmEnabled = !operationPending && activeUpdates.isNotEmpty(),
                    cancelEnabled = !operationPending,
                    onCancel = { onAction(AgentSkillsAction.CancelSkillUpdates) },
                    onConfirm = { onAction(AgentSkillsAction.ConfirmSkillUpdates) },
                )
            }

            val tokenFieldState = rememberDraftTextFieldState(editingToken) { editingToken = it }
            GlassDialog(
                show = showTokenDialog,
                backdrop = overlayBackdrop,
                title = stringResource(R.string.skills_github_token_dialog_title),
                summary = stringResource(R.string.skills_github_token_dialog_summary),
                onDismissRequest = { showTokenDialog = false },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SecureTextField(
                        state = tokenFieldState,
                        label = stringResource(R.string.skills_github_token_field_label),
                        visible = tokenVisible,
                        colors = glassOverlayTextFieldColors(),
                        trailingIcon = {
                            IconButton(onClick = { tokenVisible = !tokenVisible }) {
                                Icon(
                                    imageVector = if (tokenVisible) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                                    contentDescription = stringResource(
                                        if (tokenVisible) R.string.page_hide_bb0e7e else R.string.page_show_71b677,
                                    ),
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DialogActions(
                        confirmText = stringResource(R.string.action_save),
                        onCancel = { showTokenDialog = false },
                        onConfirm = {
                            val tokenToSave = editingToken.trim().takeIf(String::isNotBlank)
                            scope.launch(Dispatchers.IO) {
                                SettingsDataStore.setGithubToken(tokenToSave)
                            }
                            showTokenDialog = false
                        },
                    )
                }
            }

            val activeDeleteSkill = deleteTarget ?: retainedDeleteTarget
            GlassDialog(
                show = deleteTarget != null,
                backdrop = overlayBackdrop,
                title = stringResource(R.string.ui_delete_user_skills_f319a9),
                summary = activeDeleteSkill?.let { skill ->
                    stringResource(R.string.skills_delete_summary, skill.name)
                },
                onDismissRequest = { deleteTarget = null },
                onDismissFinished = { if (deleteTarget == null) retainedDeleteTarget = null },
            ) {
                DialogActions(
                    confirmText = stringResource(R.string.ui_delete_3755f5),
                    destructive = true,
                    confirmEnabled = !operationPending && activeDeleteSkill != null,
                    onCancel = { deleteTarget = null },
                    onConfirm = {
                        val target = activeDeleteSkill
                        deleteTarget = null
                        if (target != null) onAction(AgentSkillsAction.DeleteSkill(target.id))
                    },
                )
            }

            val activeNotice = state.notice ?: retainedNotice
            GlassDialog(
                show = state.notice != null,
                backdrop = overlayBackdrop,
                title = activeNotice?.title,
                summary = activeNotice?.message,
                onDismissRequest = { onAction(AgentSkillsAction.DismissNotice) },
                onDismissFinished = { if (state.notice == null) retainedNotice = null },
            ) {
                GlassDialogButton(
                    onClick = { onAction(AgentSkillsAction.DismissNotice) },
                    role = if (activeNotice?.isError == true) {
                        GlassDialogButtonRole.Normal
                    } else {
                        GlassDialogButtonRole.Primary
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.ui_knew_cb63c6),
                        style = MiuixTheme.textStyles.button,
                    )
                }
            }
        },
    ) {
        item(key = "zip-import") {
            SmallTitle(stringResource(R.string.ui_install_087db6))
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp),
            ) {
                ArrowPreference(
                    title = if (state.isImporting) stringResource(R.string.skills_checking_package) else stringResource(R.string.skills_import_zip),
                    summary = if (state.isImporting) {
                        stringResource(R.string.skills_installing_package)
                    } else {
                        stringResource(R.string.skills_choose_package)
                    },
                    endActions = {
                        if (state.isImporting) {
                            InfiniteProgressIndicator(size = 20.dp)
                        }
                    },
                    enabled = !operationPending,
                    onClick = openZipPicker,
                )
                ArrowPreference(
                    title = stringResource(R.string.skills_github_token_title),
                    summary = stringResource(
                        if (githubToken.isNullOrBlank()) {
                            R.string.skills_github_token_unconfigured
                        } else {
                            R.string.skills_github_token_configured
                        },
                    ),
                    enabled = !operationPending,
                    onClick = {
                        editingToken = githubToken.orEmpty()
                        tokenVisible = false
                        showTokenDialog = true
                    },
                )
                ArrowPreference(
                    title = stringResource(
                        when {
                            state.isCheckingUpdates -> R.string.skills_update_checking
                            state.isUpdatingSkills -> R.string.skills_update_applying
                            else -> R.string.skills_update_check_title
                        },
                    ),
                    summary = stringResource(R.string.skills_update_check_summary),
                    endActions = {
                        if (state.isCheckingUpdates || state.isUpdatingSkills) {
                            InfiniteProgressIndicator(size = 20.dp)
                        }
                    },
                    enabled = !operationPending,
                    onClick = { onAction(AgentSkillsAction.CheckSkillUpdates(null)) },
                )
            }
        }

        if (builtinInstalled.isNotEmpty()) {
            item(key = "builtin") {
                SmallTitle(stringResource(R.string.ui_built_in_skills_1ceedf))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    builtinInstalled.forEach { skill ->
                        key(skill.id) {
                            SkillSwitchRow(
                                skill = skill,
                                enabled = !operationPending,
                                onToggle = { enabled ->
                                    onAction(AgentSkillsAction.ToggleSkill(skill.id, enabled))
                                },
                                onEditSkill = { onAction(AgentSkillsAction.EditSkill(skill.id)) },
                                onResetBuiltin = { onAction(AgentSkillsAction.ResetBuiltin(skill.id)) },
                            )
                        }
                    }
                }
            }
        }

        if (userInstalled.isNotEmpty()) {
            item(key = "user") {
                SmallTitle(stringResource(R.string.ui_user_skills_748e7f))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    userInstalled.forEach { skill ->
                        key(skill.id) {
                            SkillSwitchRow(
                                skill = skill,
                                enabled = !operationPending,
                                onToggle = { enabled ->
                                    onAction(AgentSkillsAction.ToggleSkill(skill.id, enabled))
                                },
                                onEditSkill = { onAction(AgentSkillsAction.EditSkill(skill.id)) },
                                onCheckUpdate = if (skill.canCheckUpdate) ({
                                    onAction(AgentSkillsAction.CheckSkillUpdates(skill.id))
                                }) else null,
                                onDelete = { deleteTarget = skill },
                            )
                        }
                    }
                }
            }
        }

        if (removed.isNotEmpty()) {
            item(key = "removed") {
                SmallTitle(stringResource(R.string.ui_removed_4e5c49))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    removed.forEach { skill ->
                        key(skill.id) {
                            BasicComponent(
                                title = skill.name,
                                summary = stringResource(R.string.ui_click_to_reinstall_dc60de),
                                enabled = !operationPending,
                                onClick = {
                                    onAction(AgentSkillsAction.ReinstallBuiltin(skill.id))
                                },
                            )
                        }
                    }
                }
            }
        }

        if (state.skills.isEmpty() && state.isLoading) {
            item(key = "loading") {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    InfiniteProgressIndicator(size = 24.dp)
                }
            }
        }
        if (state.skills.isEmpty() && !state.isLoading) {
            item(key = "empty") {
                ListEmptyState(
                    title = stringResource(R.string.ui_no_skills_installed_yet_4e960f),
                    summary = stringResource(R.string.skills_choose_package),
                    icon = Icons.Rounded.FolderZip,
                    action = {
                        TextButton(
                            text = stringResource(R.string.skills_import_zip),
                            enabled = !operationPending,
                            onClick = openZipPicker,
                        )
                    },
                )
            }
        }
    }
}
