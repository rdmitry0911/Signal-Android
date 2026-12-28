/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.spp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SppRegisterAccountParams(
  val identity: SppRegistrationIdentity,
  val server: SppRegistrationServerSelection,
  val authorization: SppRegistrationAuthorization,
  val clientRuntimeId: String
)

@Serializable
data class SppRegistrationIdentity(
  val kind: SppRegistrationIdentityKind,
  val value: String
)

@Serializable
enum class SppRegistrationIdentityKind {
  @SerialName("mobile_number_e164")
  MOBILE_NUMBER_E164,

  @SerialName("domain_name")
  DOMAIN_NAME
}

@Serializable
data class SppRegistrationServerSelection(
  val kind: SppRegistrationServerKind,
  val baseUrl: String? = null,
  val trustRoot: SppRegistrationTrustRoot? = null
)

@Serializable
enum class SppRegistrationServerKind {
  @SerialName("official_signal_service")
  OFFICIAL_SIGNAL_SERVICE,

  @SerialName("local_signal_server")
  LOCAL_SIGNAL_SERVER
}

@Serializable
data class SppRegistrationTrustRoot(
  val mode: SppRegistrationTrustRootMode,
  val pemInline: String? = null
)

@Serializable
enum class SppRegistrationTrustRootMode {
  @SerialName("system_ca")
  SYSTEM_CA,

  @SerialName("pinned_pem")
  PINNED_PEM,

  @SerialName("local_fixture_dev")
  LOCAL_FIXTURE_DEV
}

@Serializable
data class SppRegistrationAuthorization(
  val mode: SppRegistrationAuthorizationMode,
  val phoneNumberE164: String? = null,
  val smsCode: String? = null,
  val captchaToken: String? = null,
  val operatorArtifactId: String? = null
)

@Serializable
enum class SppRegistrationAuthorizationMode {
  @SerialName("operator_owned_phone_sms_captcha")
  OPERATOR_OWNED_PHONE_SMS_CAPTCHA,

  @SerialName("none")
  NONE
}

@Serializable
data class SppRegisterAccountResult(
  val registrationStatus: SppRegisterAccountStatus,
  val selectedServer: SppRegistrationServerSelection,
  val serverResponseSummary: SppRegistrationServerResponseSummary,
  val evidenceArtifactIds: List<String>,
  val protectionState: SppProtectionState,
  val failureReason: String? = null
)

@Serializable
enum class SppRegisterAccountStatus {
  @SerialName("registered_local_signal_server")
  REGISTERED_LOCAL_SIGNAL_SERVER,

  @SerialName("registered_official_signal_service")
  REGISTERED_OFFICIAL_SIGNAL_SERVICE,

  @SerialName("blocked_operator_action_required")
  BLOCKED_OPERATOR_ACTION_REQUIRED,

  @SerialName("rejected_invalid_selection")
  REJECTED_INVALID_SELECTION
}

@Serializable
data class SppRegistrationServerResponseSummary(
  val transport: SppRegistrationTransportKind,
  val statusCode: Int? = null,
  val requestId: String? = null
)

@Serializable
enum class SppRegistrationTransportKind {
  @SerialName("https")
  HTTPS,

  @SerialName("https_pinned")
  HTTPS_PINNED,

  @SerialName("blocked")
  BLOCKED,

  @SerialName("unsent")
  UNSENT
}

@Serializable
enum class SppProtectionState {
  @SerialName("plugin_protection_required_not_attempted")
  PLUGIN_PROTECTION_REQUIRED_NOT_ATTEMPTED,

  @SerialName("plugin_protection_attempted_success")
  PLUGIN_PROTECTION_ATTEMPTED_SUCCESS,

  @SerialName("plugin_protection_attempted_failure")
  PLUGIN_PROTECTION_ATTEMPTED_FAILURE,

  @SerialName("plugin_protection_not_applicable")
  PLUGIN_PROTECTION_NOT_APPLICABLE
}
