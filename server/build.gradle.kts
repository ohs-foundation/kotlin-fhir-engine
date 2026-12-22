plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.kotlin.serialization)
  application
}

kotlin {
  jvmToolchain(21)
  compilerOptions {
    optIn.addAll("kotlin.time.ExperimentalTime", "kotlin.uuid.ExperimentalUuidApi")
  }
}

application { mainClass.set("dev.ohs.fhir.server.MainKt") }

dependencies {
  api(project(":engine"))
  api(libs.fhir.model.r4)
  api(libs.ktor.server.core)

  implementation(libs.kermit)
  implementation(libs.kotlinx.coroutines.core)
  implementation(libs.kotlinx.datetime)
  implementation(libs.kotlinx.serialization.json)
  implementation(libs.ktor.server.cio)
  implementation(libs.ktor.server.default.headers)
  implementation(libs.ktor.server.status.pages)

  testImplementation(libs.kotest.assertions.core)
  testImplementation(libs.kotlin.test)
  testImplementation(libs.kotlin.test.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.ktor.server.test.host)
}
