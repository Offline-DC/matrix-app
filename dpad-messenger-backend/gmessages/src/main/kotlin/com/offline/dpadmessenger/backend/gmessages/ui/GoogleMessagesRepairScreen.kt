package com.offline.dpadmessenger.backend.gmessages.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.offline.dpadmessenger.focus.dpadFocusHighlight
import com.offline.dpadmessenger.focus.onDpadAction

/** Where the emoji-only re-link is, for [GoogleMessagesRepairScreen]. */
sealed interface RepairUiState {
    /** Signing in to Google with the stored login, before any emoji. */
    data object Working : RepairUiState

    /** Google rate-limited the freshness step; we are waiting it out. */
    data class Securing(val waitMs: Long) : RepairUiState

    /** The emoji to tap in Google Messages on the phone. */
    data class Emoji(val emoji: String) : RepairUiState

    /** The re-pair failed but the login is kept, so it can be retried. */
    data class Failed(val message: String?) : RepairUiState
}

/**
 * The emoji-only re-link: shown instead of the reconnect page while the device
 * re-pairs from its stored Google login. One primary action per state, plus a
 * way out to the full computer sign-in, both D-pad focusable.
 */
@Composable
fun GoogleMessagesRepairScreen(
    state: RepairUiState,
    onRetry: () -> Unit,
    onUseComputer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Focus goes to "Try again" only once something failed. While reconnecting or
    // showing the emoji nothing is focused on purpose: a reflex OK press must not
    // abandon the re-link. D-pad down still reaches the computer option.
    val primaryFocus = remember { FocusRequester() }
    val failed = state is RepairUiState.Failed
    LaunchedEffect(failed) { if (failed) runCatching { primaryFocus.requestFocus() } }

    val (title, body) = when (state) {
        RepairUiState.Working -> Pair(
            "Reconnecting…",
            "Using your saved Google login. This takes a few seconds.",
        )
        is RepairUiState.Securing -> Pair(
            "Reconnecting…",
            "Google asked us to wait about ${(state.waitMs / 1000).coerceAtLeast(1)} seconds. " +
                "Still working.",
        )
        is RepairUiState.Emoji -> Pair(
            "Tap this emoji on your phone",
            "Open Google Messages on your smartphone and tap the matching emoji.",
        )
        is RepairUiState.Failed -> Pair(
            "Couldn't reconnect",
            state.message ?: "Make sure your smartphone is on and Google Messages is open, then try again.",
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (state is RepairUiState.Working || state is RepairUiState.Securing) {
                CircularProgressIndicator(modifier = Modifier.padding(bottom = 16.dp))
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            if (state is RepairUiState.Emoji) {
                Text(
                    text = state.emoji,
                    fontSize = 56.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp),
            )
            if (state is RepairUiState.Failed) {
                RepairButton(
                    label = "Try again",
                    primary = true,
                    onClick = onRetry,
                    modifier = Modifier.padding(top = 20.dp).focusRequester(primaryFocus),
                )
                RepairButton(
                    label = "Sign in on a computer",
                    primary = false,
                    onClick = onUseComputer,
                    modifier = Modifier.padding(top = 12.dp),
                )
            } else {
                RepairButton(
                    label = "Sign in on a computer instead",
                    primary = false,
                    onClick = onUseComputer,
                    modifier = Modifier.padding(top = 20.dp),
                )
            }
        }
    }
}

@Composable
private fun RepairButton(
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(24.dp)
    val bg = if (primary) MaterialTheme.colorScheme.primary else Color.Transparent
    val fg = if (primary) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(shape)
            .background(bg)
            .dpadFocusHighlight(shape = shape, borderColor = if (primary) fg else MaterialTheme.colorScheme.primary)
            .focusable()
            .onDpadAction { onClick(); true }
            .padding(horizontal = 24.dp, vertical = 12.dp),
    ) {
        Text(text = label, style = MaterialTheme.typography.labelLarge, color = fg)
    }
}
