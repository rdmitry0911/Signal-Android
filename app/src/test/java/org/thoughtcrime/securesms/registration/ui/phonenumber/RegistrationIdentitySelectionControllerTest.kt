/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.registration.ui.phonenumber

import android.app.Application
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.R

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE)
class RegistrationIdentitySelectionControllerTest {

  @Test
  fun serverSelectorTogglesBetweenPhoneAndDomainFields() {
    val activity = Robolectric.buildActivity(AppCompatActivity::class.java).setup().get()
    activity.setContentView(R.layout.fragment_registration_enter_phone_number)

    val flowRoot = activity.findViewById<View>(R.id.scroll_view)
    val serverSelector = activity.findViewById<MaterialButtonToggleGroup>(R.id.server_selector)
    val phoneFields = activity.findViewById<View>(R.id.phone_registration_fields)
    val domainFields = activity.findViewById<View>(R.id.domain_registration_fields)
    val resultState = activity.findViewById<TextView>(R.id.registration_result_state)
    val serverBaseUrl = activity.findViewById<TextInputLayout>(R.id.server_base_url).editText as TextInputEditText

    val controller = RegistrationIdentitySelectionController(
      serverSelector = serverSelector,
      phoneFields = phoneFields,
      domainFields = domainFields,
      resultState = resultState
    )

    controller.bind(baseUrlProvider = { serverBaseUrl.text })

    assertEquals("host.android.registration.flow", flowRoot.contentDescription.toString())
    assertEquals("host.android.registration.server_selector", serverSelector.contentDescription.toString())

    assertEquals(View.VISIBLE, phoneFields.visibility)
    assertEquals(View.GONE, domainFields.visibility)
    assertEquals(
      activity.getString(R.string.RegistrationActivity_registration_selector_mobile_result),
      resultState.text.toString()
    )

    activity.findViewById<View>(R.id.domain_name_selector).performClick()

    assertEquals(View.GONE, phoneFields.visibility)
    assertEquals(View.VISIBLE, domainFields.visibility)
    assertTrue(resultState.text.toString().startsWith(activity.getString(R.string.RegistrationActivity_registration_selector_domain_result, "")))

    serverBaseUrl.setText("http://10.0.2.2:8080")
    controller.refresh()

    assertEquals(
      activity.getString(R.string.RegistrationActivity_registration_selector_domain_result, ": http://10.0.2.2:8080"),
      resultState.text.toString()
    )
  }
}
