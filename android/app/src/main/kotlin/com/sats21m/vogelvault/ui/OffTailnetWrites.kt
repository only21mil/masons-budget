package com.sats21m.vogelvault.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import com.sats21m.vogelvault.R
import com.sats21m.vogelvault.data.RowReadFailure
import com.sats21m.vogelvault.ui.theme.LocalLedgerTheme

internal const val OFF_TAILNET_WRITE_NOTE_TEST_TAG = "off-tailnet-write-note"

/**
 * True while the phone cannot reach the household server because it is off
 * Tailscale. Wave 0 queues nothing silently, so every write control is disabled
 * and says why. Defaults to false so a screen or test with no shell is unchanged.
 */
internal val LocalOffTailnetWrites = compositionLocalOf { false }

/** Writes are unavailable when the primary read failure is the off-tailnet class. */
internal val VaultUiState.writesUnavailableOffTailnet: Boolean
    get() = primaryRowReadFailure == RowReadFailure.OFF_TAILNET

/** A write control stays enabled only when it was enabled and the phone is on the tailnet. */
internal fun writeControlEnabled(baseEnabled: Boolean, isOffTailnet: Boolean): Boolean =
    baseEnabled && !isOffTailnet

/** Inline reason shown beside disabled write controls: "Saving needs a Tailscale connection." */
@Composable
internal fun OffTailnetWriteNote(isOffTailnet: Boolean, modifier: Modifier = Modifier) {
    if (!isOffTailnet) return
    Text(
        stringResource(R.string.convex_row_failure_off_tailnet_write_detail),
        style = LocalLedgerTheme.current.type.rowMeta,
        color = LocalLedgerTheme.current.colors.foregroundSecondary,
        modifier = modifier.fillMaxWidth()
            .testTag(OFF_TAILNET_WRITE_NOTE_TEST_TAG)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}
