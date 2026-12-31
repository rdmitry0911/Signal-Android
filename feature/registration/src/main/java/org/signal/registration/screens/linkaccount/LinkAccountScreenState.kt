/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.registration.screens.linkaccount

import org.signal.registration.screens.quickrestore.QrState

data class LinkAccountScreenState(
  val qrCodeState: QrState = QrState.Loading,
  val displayQrOverlay: Boolean = false,
  val isRegistering: Boolean = false,
  val isWaitingForPrimary: Boolean = false,
  val showError: Boolean = false,
  val showDeleteDataDialog: Boolean = false,
  val showCreateAccount: Boolean = true,
  /** What went wrong if [showError] is set. */
  val error: Error = Error.OTHER
) {
  enum class Error {
    /** The service does not accept this version any more. */
    EXPIRED,
    TOO_MANY_DEVICES,
    RATE_LIMITED,
    NETWORK,
    OTHER
  }
}
