plugins {
  id("signal-library")
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "org.signal.spp.ui"

  buildFeatures {
    compose = true
  }
}

dependencies {
  implementation(project(":spp:spp-protocol"))
  implementation(project(":spp:spp-host"))
  implementation(project(":core:ui"))
  implementation(libs.kotlinx.serialization.json)

  platform(libs.androidx.compose.bom).let { composeBom ->
    implementation(composeBom)
  }

  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui.tooling.preview)
  debugImplementation(libs.androidx.compose.ui.tooling.core)
}
