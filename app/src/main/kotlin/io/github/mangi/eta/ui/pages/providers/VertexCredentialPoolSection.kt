@file:android.annotation.SuppressLint("LocalContextGetResourceValueCall")

package io.github.mangi.eta.ui.pages.providers

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.itos.coui.layout.CouiPageDefaults
import com.itos.coui.layout.Divider
import com.itos.coui.text.CouiTextKind
import com.itos.coui.text.Text as CouiText
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.VertexAiServiceAccountAuth
import io.github.mangi.eta.agent.model.VertexCredentialEntry
import io.github.mangi.eta.agent.model.VertexCredentialMergeResult
import io.github.mangi.eta.agent.model.VertexCredentialRotation
import io.github.mangi.eta.data.model.AppearanceUiStyle
import io.github.mangi.eta.ui.app.LocalUiStyle
import io.github.mangi.eta.ui.components.MiuixDialogActions
import io.github.mangi.eta.ui.components.coui.CouiIcon
import io.github.mangi.eta.ui.components.coui.CouiInputDialog
import io.github.mangi.eta.ui.components.coui.CouiPreference
import io.github.mangi.eta.ui.components.coui.CouiSettingsIcon
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

internal fun parseDraftCredentialPool(apiKey: String): List<VertexCredentialEntry> {
    if (!VertexAiServiceAccountAuth.looksLikeServiceAccountJson(apiKey)) {
        return emptyList()
    }
    return runCatching { VertexAiServiceAccountAuth.parseServiceAccountPool(apiKey) }
        .getOrDefault(emptyList())
}

internal fun applyVertexCredentialImport(
    draft: ProviderConfigDraft,
    rawInputs: List<String>,
    providerId: String = "",
): Pair<ProviderConfigDraft, VertexCredentialMergeResult> {
    val existing = parseDraftCredentialPool(draft.apiKey)
    val merge = VertexAiServiceAccountAuth.mergeRawCredentials(existing, rawInputs)
    if (merge.addedCount == 0) {
        return draft to merge
    }

    val firstCreds = merge.entries.first().credentials
    val currentBase = draft.baseUrl.trim()
    val shouldUpdateBaseUrl = currentBase.isBlank() ||
        currentBase == "https://generativelanguage.googleapis.com" ||
        currentBase.contains("aiplatform.googleapis.com", ignoreCase = true)
    val currentLocation = if (currentBase.contains("aiplatform.googleapis.com", ignoreCase = true)) {
        VertexAiServiceAccountAuth.resolveLocation(currentBase, firstCreds.defaultLocation)
    } else {
        firstCreds.defaultLocation
    }
    val newBaseUrl = if (
        shouldUpdateBaseUrl &&
        (existing.isEmpty() || currentBase.isBlank() || currentBase == "https://generativelanguage.googleapis.com")
    ) {
        VertexAiServiceAccountAuth.buildDefaultVertexBaseUrl(firstCreds.projectId, currentLocation)
    } else {
        draft.baseUrl
    }
    val newName = if (draft.name.isBlank()) {
        "Gemini Enterprise (${firstCreds.projectId})"
    } else {
        draft.name
    }
    val newApiKey = VertexAiServiceAccountAuth.serializeServiceAccountPool(merge.entries)
    if (providerId.isNotBlank()) {
        VertexCredentialRotation.reconcilePool(providerId, merge.entries)
    }
    return draft.copy(
        name = newName,
        baseUrl = newBaseUrl,
        apiKey = newApiKey,
    ) to merge
}

internal fun promoteVertexCredentialAsActive(
    draft: ProviderConfigDraft,
    fingerprint: String,
    providerId: String = "",
): ProviderConfigDraft {
    val entries = parseDraftCredentialPool(draft.apiKey)
    val target = entries.firstOrNull { it.fingerprint == fingerprint } ?: return draft
    val reordered = listOf(target) + entries.filterNot { it.fingerprint == fingerprint }
    if (providerId.isNotBlank()) {
        VertexCredentialRotation.setActiveCredential(providerId, target.fingerprint)
    }
    val serialized = VertexAiServiceAccountAuth.serializeServiceAccountPool(reordered)
    return draft.copy(apiKey = serialized)
}

internal fun removeVertexCredential(
    draft: ProviderConfigDraft,
    fingerprint: String,
    providerId: String = "",
): ProviderConfigDraft {
    val entries = parseDraftCredentialPool(draft.apiKey)
    val remaining = entries.filterNot { it.fingerprint == fingerprint }
    if (remaining.size == entries.size) return draft
    if (providerId.isNotBlank()) {
        VertexCredentialRotation.reconcilePool(providerId, remaining)
    }
    val serialized = VertexAiServiceAccountAuth.serializeServiceAccountPool(remaining)
    return draft.copy(apiKey = serialized)
}

internal fun resolveActiveDraftFingerprint(
    entries: List<VertexCredentialEntry>,
    providerId: String,
): String {
    if (entries.isEmpty()) return ""
    val poolKey = VertexCredentialRotation.poolKey(providerId, entries)
    return VertexCredentialRotation.resolveActiveFingerprint(poolKey, entries)
}

internal fun formatVertexCredentialMergeSummary(result: VertexCredentialMergeResult): String {
    val parts = mutableListOf<String>()
    if (result.addedCount > 0) parts += "新增 ${result.addedCount} 个"
    if (result.duplicateCount > 0) parts += "跳过重复 ${result.duplicateCount} 个"
    if (result.invalidCount > 0) parts += "跳过无效 ${result.invalidCount} 个"
    if (result.cappedCount > 0) parts += "超出上限 ${result.cappedCount} 个"
    return if (parts.isEmpty()) {
        "未导入任何有效的服务账号 JSON 凭据"
    } else {
        parts.joinToString("，")
    }
}

internal fun formatVertexCredentialMergeSummary(
    context: Context,
    result: VertexCredentialMergeResult,
): String {
    val parts = mutableListOf<String>()
    if (result.addedCount > 0) {
        parts += context.getString(R.string.ui_vertex_import_added, result.addedCount)
    }
    if (result.duplicateCount > 0) {
        parts += context.getString(R.string.ui_vertex_import_duplicate, result.duplicateCount)
    }
    if (result.invalidCount > 0) {
        parts += context.getString(R.string.ui_vertex_import_invalid, result.invalidCount)
    }
    if (result.cappedCount > 0) {
        parts += context.getString(R.string.ui_vertex_import_capped, result.cappedCount)
    }
    return if (parts.isEmpty()) {
        context.getString(R.string.ui_vertex_import_none)
    } else {
        parts.joinToString(" · ")
    }
}

@Composable
internal fun VertexCredentialPoolSection(
    providerId: String,
    draft: ProviderConfigDraft,
    enabled: Boolean,
    onDraftChange: (ProviderConfigDraft) -> Unit,
    onImportFilesClick: () -> Unit,
    onStatusMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val uiStyle = LocalUiStyle.current
    var showPasteDialog by remember { mutableStateOf(false) }
    var pasteInput by remember { mutableStateOf("") }
    var activeSelectionVersion by remember { mutableIntStateOf(0) }

    val entries = remember(draft.apiKey) { parseDraftCredentialPool(draft.apiKey) }
    val activeFingerprint = remember(entries, providerId, activeSelectionVersion) {
        resolveActiveDraftFingerprint(entries, providerId)
    }
    val activeBadgeText = stringResource(R.string.ui_vertex_active_badge)

    when (uiStyle) {
        AppearanceUiStyle.COUI -> {
            val colors = CouiPageDefaults.themeColors()
            Divider()
            CouiPreference(
                title = stringResource(R.string.ui_vertex_import_files),
                summary = stringResource(
                    R.string.ui_vertex_import_files_summary,
                    VertexAiServiceAccountAuth.MAX_CREDENTIAL_POOL_SIZE,
                ),
                enabled = enabled,
                icon = {
                    CouiSettingsIcon(
                        icon = Icons.Rounded.FileUpload,
                        tint = colors.accent,
                        enabled = enabled,
                    )
                },
                onClick = onImportFilesClick,
            )
            Divider()
            CouiPreference(
                title = stringResource(R.string.ui_vertex_paste_json),
                summary = stringResource(R.string.ui_vertex_paste_json_summary),
                enabled = enabled,
                icon = {
                    CouiSettingsIcon(
                        icon = Icons.Rounded.ContentPaste,
                        tint = colors.accent,
                        enabled = enabled,
                    )
                },
                onClick = {
                    pasteInput = ""
                    showPasteDialog = true
                },
            )
            if (entries.isNotEmpty()) {
                Divider()
                CouiText(
                    text = stringResource(
                        R.string.ui_vertex_pool_count_summary,
                        entries.size,
                        VertexAiServiceAccountAuth.MAX_CREDENTIAL_POOL_SIZE,
                    ),
                    kind = CouiTextKind.PreferenceSummary,
                    color = colors.summary,
                    modifier = Modifier.padding(
                        horizontal = CouiPageDefaults.rowPadding,
                        vertical = 8.dp,
                    ),
                )
                entries.forEach { entry ->
                    val isActive = entry.fingerprint == activeFingerprint
                    Divider()
                    CouiPreference(
                        title = entry.credentials.clientEmail,
                        summary = entry.credentials.projectId,
                        enabled = enabled,
                        showChevron = false,
                        icon = {
                            CouiSettingsIcon(
                                icon = if (isActive) Icons.Rounded.CheckCircle else Icons.Rounded.Key,
                                tint = if (isActive) colors.accent else colors.summary,
                                enabled = enabled,
                            )
                        },
                        trailing = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (isActive) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(colors.accent.copy(alpha = 0.14f))
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    ) {
                                        CouiText(
                                            text = activeBadgeText,
                                            kind = CouiTextKind.PreferenceSummary,
                                            color = colors.accent,
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(
                                            enabled = enabled,
                                            role = Role.Button,
                                        ) {
                                            onDraftChange(
                                                removeVertexCredential(
                                                    draft = draft,
                                                    fingerprint = entry.fingerprint,
                                                    providerId = providerId,
                                                ),
                                            )
                                            activeSelectionVersion += 1
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CouiIcon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = stringResource(R.string.ui_vertex_delete_credential_cd),
                                        modifier = Modifier.size(18.dp),
                                        tint = colors.summary,
                                    )
                                }
                            }
                        },
                        onClick = {
                            onDraftChange(
                                promoteVertexCredentialAsActive(
                                    draft = draft,
                                    fingerprint = entry.fingerprint,
                                    providerId = providerId,
                                ),
                            )
                            activeSelectionVersion += 1
                        },
                    )
                }
            }
        }

        AppearanceUiStyle.MIUIX -> {
            ArrowPreference(
                title = stringResource(R.string.ui_vertex_import_files),
                summary = stringResource(
                    R.string.ui_vertex_import_files_summary,
                    VertexAiServiceAccountAuth.MAX_CREDENTIAL_POOL_SIZE,
                ),
                enabled = enabled,
                startAction = {
                    Icon(
                        imageVector = Icons.Rounded.FileUpload,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.primary,
                    )
                },
                onClick = onImportFilesClick,
            )
            ArrowPreference(
                title = stringResource(R.string.ui_vertex_paste_json),
                summary = stringResource(R.string.ui_vertex_paste_json_summary),
                enabled = enabled,
                startAction = {
                    Icon(
                        imageVector = Icons.Rounded.ContentPaste,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.primary,
                    )
                },
                onClick = {
                    pasteInput = ""
                    showPasteDialog = true
                },
            )
            if (entries.isNotEmpty()) {
                Text(
                    text = stringResource(
                        R.string.ui_vertex_pool_count_summary,
                        entries.size,
                        VertexAiServiceAccountAuth.MAX_CREDENTIAL_POOL_SIZE,
                    ),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                entries.forEach { entry ->
                    val isActive = entry.fingerprint == activeFingerprint
                    BasicComponent(
                        title = entry.credentials.clientEmail,
                        summary = entry.credentials.projectId,
                        enabled = enabled,
                        startAction = {
                            Icon(
                                imageVector = if (isActive) Icons.Rounded.CheckCircle else Icons.Rounded.Key,
                                contentDescription = null,
                                tint = if (isActive) {
                                    MiuixTheme.colorScheme.primary
                                } else {
                                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                                },
                            )
                        },
                        endActions = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (isActive) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.14f))
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    ) {
                                        Text(
                                            text = activeBadgeText,
                                            style = MiuixTheme.textStyles.footnote1,
                                            color = MiuixTheme.colorScheme.primary,
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(4.dp))
                                }
                                IconButton(
                                    onClick = {
                                        onDraftChange(
                                            removeVertexCredential(
                                                draft = draft,
                                                fingerprint = entry.fingerprint,
                                                providerId = providerId,
                                            ),
                                        )
                                        activeSelectionVersion += 1
                                    },
                                    enabled = enabled,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = stringResource(R.string.ui_vertex_delete_credential_cd),
                                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                    )
                                }
                            }
                        },
                        onClick = {
                            onDraftChange(
                                promoteVertexCredentialAsActive(
                                    draft = draft,
                                    fingerprint = entry.fingerprint,
                                    providerId = providerId,
                                ),
                            )
                            activeSelectionVersion += 1
                        },
                    )
                }
            }
        }
    }

    if (showPasteDialog) {
        val applyPaste: () -> Unit = {
            val (updatedDraft, merge) = applyVertexCredentialImport(
                draft = draft,
                rawInputs = listOf(pasteInput),
                providerId = providerId,
            )
            onDraftChange(updatedDraft)
            onStatusMessage(formatVertexCredentialMergeSummary(context, merge))
            activeSelectionVersion += 1
            showPasteDialog = false
        }
        when (uiStyle) {
            AppearanceUiStyle.COUI -> {
                CouiInputDialog(
                    visible = true,
                    title = stringResource(R.string.ui_vertex_paste_json),
                    message = stringResource(R.string.ui_vertex_paste_dialog_message),
                    value = pasteInput,
                    onValueChange = { pasteInput = it },
                    placeholder = stringResource(R.string.ui_vertex_paste_placeholder),
                    confirmText = stringResource(R.string.attachment_add),
                    confirmEnabled = pasteInput.isNotBlank(),
                    onConfirm = applyPaste,
                    onDismissRequest = { showPasteDialog = false },
                )
            }

            AppearanceUiStyle.MIUIX -> {
                WindowDialog(
                    show = true,
                    cornerRadius = DialogDefaults.CornerRadius,
                    title = stringResource(R.string.ui_vertex_paste_json),
                    summary = stringResource(R.string.ui_vertex_paste_dialog_message),
                    onDismissRequest = { showPasteDialog = false },
                ) {
                    Column {
                        TextField(
                            value = pasteInput,
                            onValueChange = { pasteInput = it },
                            label = stringResource(R.string.ui_vertex_paste_placeholder),
                            useLabelAsPlaceholder = true,
                            singleLine = false,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        MiuixDialogActions(
                            confirmText = stringResource(R.string.attachment_add),
                            confirmEnabled = pasteInput.isNotBlank(),
                            onCancel = { showPasteDialog = false },
                            onConfirm = applyPaste,
                            modifier = Modifier.padding(top = 16.dp),
                        )
                    }
                }
            }
        }
    }
}
