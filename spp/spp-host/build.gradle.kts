plugins {
  id("signal-library")
  alias(libs.plugins.kotlinx.serialization)
}

android {
  namespace = "org.signal.spp.host"

  buildFeatures {
    aidl = true
  }
}

dependencies {
  implementation(project(":spp:spp-protocol"))
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.kotlinx.coroutines.core)
}
