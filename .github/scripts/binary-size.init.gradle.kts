// Builds what binary_size.py measures, for every published multiplatform module.
//
// Usage: ./gradlew --init-script .github/scripts/binary-size.init.gradle.kts binarySizeArtifacts
//
// Writes <module>/build/binary-size/manifest.json with the artifact paths and the resolved runtime
// dependencies. JS and Wasm get library binaries here, so the engine build has no size-only setup.

import groovy.json.JsonOutput
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.tasks.bundling.AbstractArchiveTask

val webTargets = listOf("js", "wasmJs")

allprojects {
  val project = this
  pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
    pluginManager.withPlugin("com.vanniktech.maven.publish") {
      kotlinTargets(project).matching { it.name in webTargets }.configureEach {
        property("binaries")!!.withGroovyBuilder { "library"() }
      }
      project.afterEvaluate { configureBinarySize(project) }
    }
  }
}

// An init script cannot see the Kotlin and Android plugin classes, so their members are read by
// name.
fun Any.property(name: String): Any? = withGroovyBuilder { getProperty(name) }

@Suppress("UNCHECKED_CAST")
fun kotlinTargets(project: Project) =
  project.extensions.getByName("kotlin").property("targets") as NamedDomainObjectCollection<Named>

fun configureBinarySize(project: Project) {
  val targets = kotlinTargets(project)
  val android = targets.findByName("android")
  // The Android library target also reports the jvm platform type.
  val jvmTargets =
    targets
      .filter { (it.property("platformType") as Enum<*>).name == "jvm" && it != android }
      .map { it.name }

  val jars = jvmTargets.associateWith { project.tasks.named<AbstractArchiveTask>("${it}Jar") }
  val aar = android?.let { project.tasks.named("bundleAndroidMainAar") }
  // Development binaries: a production library keeps only @JsExport declarations, and the module
  // has none, so dead-code elimination would leave it nearly empty.
  val web =
    webTargets
      .filter { targets.findByName(it) != null }
      .associateWith { project.tasks.named("${it}DevelopmentLibraryCompileSync") }
  // The npm packages the browser loads at runtime are installed into the root build.
  val npmInstalls =
    listOf("kotlinNpmInstall", "kotlinWasmNpmInstall").mapNotNull {
      project.rootProject.tasks.findByName(it)
    }
  val classpaths = jvmTargets.associateWith { "${it}RuntimeClasspath" }.toMutableMap()
  if (android != null) classpaths["android"] = "androidRuntimeClasspath"

  project.tasks.register("binarySizeArtifacts") {
    group = "reporting"
    description = "Builds the artifacts and writes the manifest that binary_size.py reads."
    dependsOn(jars.values, web.values, npmInstalls, listOfNotNull(aar))
    val manifest = project.layout.buildDirectory.file("binary-size/manifest.json")
    outputs.file(manifest)
    outputs.upToDateWhen { false }

    doLast {
      val report =
        mapOf(
          "project" to project.path,
          "name" to project.name,
          "namespace" to android?.property("namespace"),
          "rootBuildDir" to project.rootProject.layout.buildDirectory.get().asFile.absolutePath,
          "jvm" to jars.mapValues { it.value.get().archiveFile.get().asFile.absolutePath },
          "android" to aar?.get()?.outputs?.files?.singleFile?.absolutePath,
          "web" to web.mapValues { fileOf(it.value.get().property("destinationDirectory")) },
          // The JS output names the module's own files after this.
          "jsModuleName" to
            targets.findByName("js")?.let { (it.property("outputModuleName") as Provider<*>).get() },
          "dependencies" to classpaths.mapValues { resolveRuntime(project, it.value) },
        )
      val file = manifest.get().asFile
      file.parentFile.mkdirs()
      file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(report)))
    }
  }
}

// Some tasks expose a Provider, others a plain File.
fun fileOf(value: Any?): String {
  val resolved = if (value is Provider<*>) value.get() else value
  return ((resolved as? File) ?: (resolved as FileSystemLocation).asFile).absolutePath
}

// Not lenient, so a dependency that cannot be resolved fails the build.
fun resolveRuntime(project: Project, configuration: String): List<Map<String, Any?>> =
  project.configurations
    .getByName(configuration)
    .incoming
    .artifacts
    .artifacts
    .mapNotNull { artifact ->
      val id = artifact.id.componentIdentifier
      if (id is ProjectComponentIdentifier) return@mapNotNull null
      val entry =
        mutableMapOf<String, Any?>(
          "file" to artifact.file.absolutePath,
          "bytes" to artifact.file.length(),
        )
      if (id is ModuleComponentIdentifier) {
        entry["module"] = "${id.group}:${id.module}"
        entry["version"] = id.version
      } else {
        entry["module"] = artifact.file.name
      }
      entry
    }
    .distinctBy { it["file"] }
    .sortedBy { it["module"] as String }
