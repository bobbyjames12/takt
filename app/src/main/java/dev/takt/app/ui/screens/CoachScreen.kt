package dev.takt.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.takt.app.ui.CoachMessage
import dev.takt.app.ui.TaktViewModel
import dev.takt.app.ui.components.TaktBlock
import dev.takt.app.ui.components.TaktRowDivider
import dev.takt.app.ui.theme.LocalReducedMotion
import dev.takt.app.ui.theme.TaktColors
import dev.takt.app.ui.theme.TaktMotion

private val DEFAULT_PROMPTS = listOf(
    "Что снижает моё восстановление?",
    "Какую нагрузку дать сегодня?",
    "Как сон влияет на мой бег?"
)

/**
 * AI coach chat, shown as the «Коуч» pane inside the Journal tab.
 * No header of its own; the composer sits at the bottom.
 */
@Composable
fun CoachPane(
    vm: TaktViewModel,
    onOpenDevices: () -> Unit,
    modifier: Modifier = Modifier
) {
    val messages by vm.coachMessages.collectAsStateWithLifecycle()
    val busy by vm.aiChatBusy.collectAsStateWithLifecycle()
    val aiConfig by vm.aiConfig.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val hasKey = aiConfig.apiKey.isNotBlank()

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.size)
        }
    }

    Column(modifier = modifier) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!hasKey) {
                item {
                    TaktBlock(onClick = onOpenDevices, padding = 16.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Добавить ключ ИИ",
                                style = MaterialTheme.typography.titleMedium,
                                color = TaktColors.TextPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = TaktColors.TextSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            if (messages.isEmpty()) {
                item {
                    TaktBlock(padding = 0.dp) {
                        DEFAULT_PROMPTS.forEachIndexed { idx, prompt ->
                            if (idx > 0) TaktRowDivider()
                            Text(
                                text = prompt,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (hasKey) TaktColors.TextPrimary else TaktColors.TextTertiary,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp)
                                    .clickable(enabled = !busy, role = Role.Button) {
                                        if (hasKey) vm.askAiAnalyst(prompt) else onOpenDevices()
                                    }
                                    .padding(horizontal = 16.dp, vertical = 15.dp)
                            )
                        }
                    }
                }
            } else {
                item(key = "coach_clear") {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                        TextButton(onClick = { vm.clearCoachHistoryWithUndo() }) {
                            Text(
                                "Очистить",
                                style = MaterialTheme.typography.bodySmall,
                                color = TaktColors.TextSecondary
                            )
                        }
                    }
                }
                items(messages, key = { it.id }) { msg ->
                    CoachBubble(msg, modifier = Modifier.animateItem())
                }
                item(key = "coach_typing") {
                    AnimatedVisibility(
                        visible = busy,
                        enter = fadeIn(tween(TaktMotion.DurationFeedbackMs)),
                        exit = fadeOut(tween(100))
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(vertical = 8.dp)
                                .size(16.dp),
                            strokeWidth = 2.dp,
                            color = TaktColors.TextSecondary
                        )
                    }
                }
            }
        }

        HorizontalDivider(thickness = 0.75.dp, color = TaktColors.NavHairline)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(TaktColors.Background)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                maxLines = 3,
                placeholder = {
                    Text(
                        text = "Спросить…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TaktColors.TextTertiary
                    )
                },
                shape = RoundedCornerShape(24.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = TaktColors.TextSecondary,
                    unfocusedBorderColor = Color.Transparent,
                    focusedContainerColor = TaktColors.Surface,
                    unfocusedContainerColor = TaktColors.Surface,
                    focusedTextColor = TaktColors.TextPrimary,
                    unfocusedTextColor = TaktColors.TextPrimary
                )
            )
            val canSend = input.isNotBlank() && !busy
            val reduced = LocalReducedMotion.current
            val sendBg by animateColorAsState(
                targetValue = if (canSend) TaktColors.PureWhite else TaktColors.SurfaceElevated,
                animationSpec = TaktMotion.colorSpec(TaktMotion.DurationFeedbackMs, reduced),
                label = "sendBg"
            )
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(sendBg)
                    .clickable(enabled = canSend, role = Role.Button) {
                        if (hasKey) {
                            vm.askAiAnalyst(input)
                            input = ""
                        } else {
                            onOpenDevices()
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = TaktColors.TextSecondary
                    )
                } else {
                    Icon(
                        Icons.Rounded.ArrowUpward,
                        contentDescription = "Отправить",
                        tint = if (canSend) Color.Black else TaktColors.TextTertiary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CoachBubble(message: CoachMessage, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = if (message.isUser) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(if (message.isUser) 0.84f else 0.96f),
            shape = RoundedCornerShape(14.dp),
            color = if (message.isUser) TaktColors.SurfaceElevated else TaktColors.Surface
        ) {
            Text(
                text = message.text,
                style = MaterialTheme.typography.bodyMedium,
                lineHeight = 21.sp,
                color = TaktColors.TextPrimary,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )
        }
    }
}
