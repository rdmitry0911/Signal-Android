/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.registration.ui.phonenumber

import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.material.button.MaterialButtonToggleGroup
import org.thoughtcrime.securesms.R

internal enum class RegistrationIdentityKind {
  MOBILE_NUMBER_E164,
  DOMAIN_NAME
}

internal class RegistrationIdentitySelectionController(
  private val serverSelector: MaterialButtonToggleGroup,
  private val phoneFields: View,
  private val domainFields: View,
  private val resultState: TextView
) {
  private var currentSelection: RegistrationIdentityKind = RegistrationIdentityKind.MOBILE_NUMBER_E164
  private var baseUrlProvider: (() -> CharSequence?)? = null

  fun bind(
    defaultSelection: RegistrationIdentityKind = RegistrationIdentityKind.MOBILE_NUMBER_E164,
    baseUrlProvider: (() -> CharSequence?)? = null,
    onSelectionChanged: (RegistrationIdentityKind) -> Unit = {}
  ) {
    this.baseUrlProvider = baseUrlProvider
    serverSelector.clearOnButtonCheckedListeners()
    serverSelector.addOnButtonCheckedListener { _, checkedId, isChecked ->
      if (!isChecked) {
        return@addOnButtonCheckedListener
      }

      val selection = checkedId.toRegistrationIdentityKind() ?: return@addOnButtonCheckedListener
      applySelection(selection)
      onSelectionChanged(selection)
    }

    serverSelector.check(defaultSelection.toButtonId())
  }

  fun select(selection: RegistrationIdentityKind) {
    serverSelector.check(selection.toButtonId())
  }

  fun refresh() {
    updateResultState()
  }

  private fun applySelection(selection: RegistrationIdentityKind) {
    currentSelection = selection
    val isMobileNumber = selection == RegistrationIdentityKind.MOBILE_NUMBER_E164
    phoneFields.isVisible = isMobileNumber
    domainFields.isVisible = !isMobileNumber
    updateResultState()
  }

  private fun updateResultState() {
    resultState.isVisible = true
    resultState.text = when (currentSelection) {
      RegistrationIdentityKind.MOBILE_NUMBER_E164 -> {
        resultState.resources.getString(R.string.RegistrationActivity_registration_selector_mobile_result)
      }
      RegistrationIdentityKind.DOMAIN_NAME -> {
        val baseUrl = baseUrlProvider?.invoke()?.toString()?.trim().orEmpty()
        val suffix = if (baseUrl.isBlank()) "" else ": $baseUrl"
        resultState.resources.getString(R.string.RegistrationActivity_registration_selector_domain_result, suffix)
      }
    }
  }

  private fun Int.toRegistrationIdentityKind(): RegistrationIdentityKind? {
    return when (this) {
      R.id.mobile_number_selector -> RegistrationIdentityKind.MOBILE_NUMBER_E164
      R.id.domain_name_selector -> RegistrationIdentityKind.DOMAIN_NAME
      else -> null
    }
  }

  private fun RegistrationIdentityKind.toButtonId(): Int {
    return when (this) {
      RegistrationIdentityKind.MOBILE_NUMBER_E164 -> R.id.mobile_number_selector
      RegistrationIdentityKind.DOMAIN_NAME -> R.id.domain_name_selector
    }
  }
}
