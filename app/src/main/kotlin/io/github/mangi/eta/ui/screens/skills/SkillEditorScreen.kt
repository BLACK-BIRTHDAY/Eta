package io.github.mangi.eta.ui.screens.skills

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.skill.ParsedSkillFile
import io.github.mangi.eta.agent.skill.SkillParser
import io.github.mangi.eta.ui.components.ChoiceChip
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.markdown.MarkdownTone
import io.github.mangi.eta.ui.markdown.StaticMarkdown
import io.github.mangi.eta.ui.state.AgentSkillsStore
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val CardHorizontalPadding = 12.dp
private val CardBottomPadding = 12.dp

/**
 * SKILL.md 编辑与预览双模页面（Miuix Glass）。
 */
@Composable
internal fun SkillEditorScreen(
    skillId: String,
    skills: AgentSkillsStore,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val initialContent = remember(skillId) {
        skills.loadSkillFileContent(skillId).orEmpty()
    }
    val skillItem = skills.skillsState.skills.firstOrNull { it.id == skillId }
    val skillName = skillItem?.name?.takeIf { it.isNotBlank() } ?: skillId

    SkillEditorScreen(
        skillId = skillId,
        skillName = skillName,
        initialContent = initialContent,
        onSave = { newContent -> skills.saveSkillFileContent(skillId, newContent, fallbackName = skillName) },
        onBack = onBack,
        modifier = modifier,
    )
}

@Composable
fun SkillEditorScreen(
    skillId: String,
    skillName: String = skillId,
    initialContent: String,
    onSave: suspend (String) -> Result<Unit>,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var textFieldValue by remember(initialContent) {
        mutableStateOf(TextFieldValue(initialContent))
    }
    var hasChanges by rememberSaveable(initialContent) { mutableStateOf(false) }
    var selectedTabIndex by rememberSaveable { mutableIntStateOf(0) }
    var isSaving by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var retainedErrorMessage by remember { mutableStateOf<String?>(null) }
    if (errorMessage != null) retainedErrorMessage = errorMessage
    var showSuccessNotice by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val parsed = remember(textFieldValue.text) {
        SkillParser.parseSkillContent(textFieldValue.text)
    }

    val pageTitle = if (skillName.isNotBlank() && skillName != skillId) {
        stringResource(R.string.skills_editor_title_named, skillName)
    } else {
        stringResource(R.string.skills_editor_title_default)
    }
    val saveFailedFallback = stringResource(R.string.skills_editor_save_failed_title)

    val triggerSave: () -> Unit = {
        if (hasChanges && !isSaving) {
            scope.launch {
                isSaving = true
                errorMessage = null
                val result = onSave(textFieldValue.text)
                isSaving = false
                if (result.isSuccess) {
                    hasChanges = false
                    showSuccessNotice = true
                } else {
                    errorMessage = result.exceptionOrNull()?.message ?: saveFailedFallback
                }
            }
        }
    }

    val lines = textFieldValue.text.lines()
    val lineCount = lines.size.coerceAtLeast(1)

    ScaffoldPage(
        title = pageTitle,
        onBack = onBack,
        compactTitle = true,
        actions = {
            if (isSaving) {
                Box(
                    modifier = Modifier
                        .size(width = 48.dp, height = 36.dp)
                        .padding(end = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    InfiniteProgressIndicator(size = 20.dp)
                }
            } else {
                TextButton(
                    text = stringResource(R.string.action_save),
                    enabled = hasChanges && !isSaving,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    onClick = triggerSave,
                )
            }
        },
        overlay = {
            val overlayBackdrop = currentGlassOverlayBackdrop()
            val activeError = errorMessage ?: retainedErrorMessage
            GlassDialog(
                show = errorMessage != null,
                backdrop = overlayBackdrop,
                title = stringResource(R.string.skills_editor_save_failed_title),
                summary = activeError.orEmpty(),
                onDismissRequest = { errorMessage = null },
                onDismissFinished = { if (errorMessage == null) retainedErrorMessage = null },
            ) {
                GlassDialogButton(
                    onClick = { errorMessage = null },
                    role = GlassDialogButtonRole.Normal,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.ui_knew_cb63c6),
                        style = MiuixTheme.textStyles.button,
                    )
                }
            }

            GlassDialog(
                show = showSuccessNotice,
                backdrop = overlayBackdrop,
                title = stringResource(R.string.skills_editor_save_success_title),
                summary = stringResource(R.string.skills_editor_save_success_message),
                onDismissRequest = { showSuccessNotice = false },
            ) {
                GlassDialogButton(
                    onClick = { showSuccessNotice = false },
                    role = GlassDialogButtonRole.Primary,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.ui_knew_cb63c6),
                        style = MiuixTheme.textStyles.button,
                    )
                }
            }
        },
        modifier = modifier,
    ) {
        item(key = "mode-switcher") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = CardHorizontalPadding, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChoiceChip(
                    text = stringResource(R.string.skills_editor_tab_edit),
                    selected = selectedTabIndex == 0,
                    onClick = { selectedTabIndex = 0 },
                )
                ChoiceChip(
                    text = stringResource(R.string.skills_editor_tab_preview),
                    selected = selectedTabIndex == 1,
                    onClick = { selectedTabIndex = 1 },
                )
            }
        }

        if (selectedTabIndex == 0) {
            item(key = "editor-title") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = CardHorizontalPadding + 4.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SmallTitle("SKILL.md")
                    Text(
                        text = stringResource(
                            R.string.skills_editor_line_char_stats,
                            lineCount,
                            textFieldValue.text.length,
                        ),
                        style = MiuixTheme.textStyles.body2.copy(fontSize = 12.sp),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }

            item(key = "editor-card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = CardHorizontalPadding)
                        .padding(bottom = CardBottomPadding)
                        .imePadding(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 12.dp),
                    ) {
                        val gutterNumbers = (1..lineCount).joinToString("\n")
                        Text(
                            text = gutterNumbers,
                            style = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                                lineHeight = 20.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantActions,
                            ),
                            modifier = Modifier.padding(start = 12.dp, end = 10.dp),
                        )

                        BasicTextField(
                            value = textFieldValue,
                            onValueChange = {
                                textFieldValue = it
                                hasChanges = true
                            },
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                                lineHeight = 20.sp,
                                color = MiuixTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp)
                                .defaultMinSize(minHeight = 400.dp),
                        )
                    }
                }
            }
        } else {
            item(key = "preview-metadata") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = CardHorizontalPadding)
                        .padding(bottom = 8.dp),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        SkillPreviewMetadataContent(
                            parsed = parsed,
                            rawText = textFieldValue.text,
                            fallbackSkillName = skillName,
                        )
                    }
                }
            }

            item(key = "preview-body-title") {
                SmallTitle(stringResource(R.string.skills_editor_preview_body_title))
            }

            item(key = "preview-card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = CardHorizontalPadding)
                        .padding(bottom = CardBottomPadding),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        val emptyFallback = stringResource(R.string.skills_editor_empty_content)
                        val bodyText = parsed?.body?.ifBlank { null }
                            ?: textFieldValue.text.ifBlank { emptyFallback }
                        StaticMarkdown(
                            content = bodyText,
                            tone = MarkdownTone.Answer,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SkillPreviewMetadataContent(
    parsed: ParsedSkillFile?,
    rawText: String,
    fallbackSkillName: String,
) {
    val parsedName = parsed?.frontmatter?.get("name")?.takeIf { it.isNotBlank() }
    val derivedName = SkillParser.extractTitleFromMarkdown(parsed?.body ?: rawText)
    val effectiveName = parsedName ?: derivedName ?: fallbackSkillName
    val isDerived = parsedName == null && (derivedName != null || fallbackSkillName.isNotBlank())

    val parsedDesc = parsed?.frontmatter?.get("description")?.takeIf { it.isNotBlank() }
        ?: SkillParser.extractSummaryFromMarkdown(parsed?.body ?: rawText)

    Text(
        text = if (isDerived) {
            stringResource(R.string.skills_editor_skill_name_derived, effectiveName)
        } else {
            stringResource(R.string.skills_editor_skill_name, effectiveName)
        },
        style = MiuixTheme.textStyles.headline1,
        fontWeight = FontWeight.Medium,
        color = MiuixTheme.colorScheme.onBackground,
    )

    if (!parsedDesc.isNullOrBlank()) {
        Text(
            text = parsedDesc,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(top = 4.dp),
        )
    }

    val otherMetadata = parsed?.frontmatter?.filterKeys { it != "name" && it != "description" }.orEmpty()
    if (otherMetadata.isNotEmpty()) {
        Text(
            text = otherMetadata.entries.joinToString(" | ") { "${it.key}: ${it.value}" },
            style = MiuixTheme.textStyles.body2.copy(fontSize = 12.sp),
            color = MiuixTheme.colorScheme.onSurfaceVariantActions,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}
