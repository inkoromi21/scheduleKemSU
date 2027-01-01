plugins {
    id("com.google.devtools.ksp") version "2.2.10-2.0.2" apply false
    id("com.android.application") version "9.4.1" apply false
    id("org.jetbrains.kotlin.android") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.10" apply false
}

// Isolated quality tool configurations (decoupled from AGP/Kotlin/KSP classpaths).
val ktlintCli = configurations.create("ktlintCli") {
  attributes {
    attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
    attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
  }
}
val detektCli = configurations.create("detektCli")
val detektPlugins = configurations.create("detektPlugins")

dependencies {
  ktlintCli("com.pinterest.ktlint:ktlint-cli:1.8.0")
  detektCli("io.gitlab.arturbosch.detekt:detekt-cli:1.23.8")
  detektPlugins("io.nlopez.compose.rules:detekt:0.4.27")
}

val kotlinSourceGlobs = listOf(
  "app/src/main/java/**/*.kt",
  "app/src/storageCheck/java/**/*.kt",
  "app/src/testStorageCheck/java/**/*.kt",
  "app/src/test/java/**/*.kt",
  "app/src/testShared/java/**/*.kt",
  "app/src/androidTest/java/**/*.kt",
  "tools/**/*.kt",
  "!**/build/**",
)

val detektInputs = listOf(
  "app/src/main/java",
  "app/src/storageCheck/java",
  "app/src/testStorageCheck/java",
  "app/src/test/java",
  "app/src/testShared/java",
  "app/src/androidTest/java",
  "tools",
).joinToString(",")

val ktlintBaseline = layout.projectDirectory.file("config/ktlint/baseline.xml")
val detektConfig = layout.projectDirectory.file("config/detekt/detekt.yml")
val detektBaseline = layout.projectDirectory.file("config/detekt/baseline.xml")

tasks.register<JavaExec>("ktlintCheck") {
  group = "verification"
  description = "Checks Kotlin code formatting with ktlint using the project baseline."
  classpath = ktlintCli
  mainClass.set("com.pinterest.ktlint.Main")
  val reportDir = layout.buildDirectory.dir("reports/ktlint").get().asFile
  doFirst { reportDir.mkdirs() }
  args(
    listOf(
      "--editorconfig=${layout.projectDirectory.file(".editorconfig").asFile.absolutePath}",
      "--baseline=${ktlintBaseline.asFile.absolutePath}",
      "--reporter=plain",
      "--reporter=checkstyle,output=${reportDir.resolve("ktlint-check.xml").absolutePath}",
    ) + kotlinSourceGlobs,
  )
}

tasks.register<JavaExec>("ktlintCheckFull") {
  group = "verification"
  description = "Runs a full diagnostic ktlint check without baseline (does not modify files)."
  classpath = ktlintCli
  mainClass.set("com.pinterest.ktlint.Main")
  val reportDir = layout.buildDirectory.dir("reports/ktlint").get().asFile
  doFirst { reportDir.mkdirs() }
  args(
    listOf(
      "--editorconfig=${layout.projectDirectory.file(".editorconfig").asFile.absolutePath}",
      "--reporter=plain-summary",
      "--reporter=plain,output=${reportDir.resolve("ktlint-full.txt").absolutePath}",
      "--reporter=checkstyle,output=${reportDir.resolve("ktlint-full.xml").absolutePath}",
    ) + kotlinSourceGlobs,
  )
}

tasks.register<JavaExec>("ktlintFormat") {
  group = "formatting"
  description = "Explicitly formats Kotlin source files with ktlint. Never run automatically."
  classpath = ktlintCli
  mainClass.set("com.pinterest.ktlint.Main")
  args(
    listOf(
      "--format",
      "--editorconfig=${layout.projectDirectory.file(".editorconfig").asFile.absolutePath}",
    ) + kotlinSourceGlobs,
  )
}

tasks.register<JavaExec>("ktlintGenerateBaseline") {
  group = "verification"
  description = "Explicitly generates the ktlint baseline file for existing violations."
  classpath = ktlintCli
  mainClass.set("com.pinterest.ktlint.Main")
  // ktlint CLI exits with code 1 when violations exist during baseline creation; doLast verifies creation.
  isIgnoreExitValue = true
  doFirst {
    ktlintBaseline.asFile.parentFile.mkdirs()
    if (ktlintBaseline.asFile.exists()) {
      ktlintBaseline.asFile.delete()
    }
  }
  args(
    listOf(
      "--editorconfig=${layout.projectDirectory.file(".editorconfig").asFile.absolutePath}",
      "--baseline=${ktlintBaseline.asFile.absolutePath}",
      "--reporter=plain-summary",
    ) + kotlinSourceGlobs,
  )
  doLast {
    val file = ktlintBaseline.asFile
    if (!file.exists() || file.length() == 0L) {
      throw GradleException("ktlintGenerateBaseline failed: baseline file was not generated at ${file.absolutePath}")
    }
  }
}

tasks.register<JavaExec>("detektCheck") {
  group = "verification"
  description = "Runs detekt static analysis with Compose rules using the project baseline."
  classpath = detektCli
  mainClass.set("io.gitlab.arturbosch.detekt.cli.Main")
  val reportDir = layout.buildDirectory.dir("reports/detekt").get().asFile
  doFirst { reportDir.mkdirs() }
  argumentProviders.add(
    CommandLineArgumentProvider {
      listOf(
        "--input",
        detektInputs,
        "--excludes",
        "**/build/**",
        "--config",
        detektConfig.asFile.absolutePath,
        "--baseline",
        detektBaseline.asFile.absolutePath,
        "--plugins",
        detektPlugins.files.joinToString(",") { pluginFile -> pluginFile.absolutePath },
        "--report",
        "txt:${reportDir.resolve("detekt-check.txt").absolutePath}",
        "--report",
        "xml:${reportDir.resolve("detekt-check.xml").absolutePath}",
      )
    },
  )
}

tasks.register<JavaExec>("detektCheckFull") {
  group = "verification"
  description = "Runs full diagnostic detekt static analysis without baseline."
  classpath = detektCli
  mainClass.set("io.gitlab.arturbosch.detekt.cli.Main")
  val reportDir = layout.buildDirectory.dir("reports/detekt").get().asFile
  doFirst { reportDir.mkdirs() }
  argumentProviders.add(
    CommandLineArgumentProvider {
      listOf(
        "--input",
        detektInputs,
        "--excludes",
        "**/build/**",
        "--config",
        detektConfig.asFile.absolutePath,
        "--plugins",
        detektPlugins.files.joinToString(",") { pluginFile -> pluginFile.absolutePath },
        "--report",
        "txt:${reportDir.resolve("detekt-full.txt").absolutePath}",
        "--report",
        "xml:${reportDir.resolve("detekt-full.xml").absolutePath}",
      )
    },
  )
}

tasks.register<JavaExec>("detektGenerateBaseline") {
  group = "verification"
  description = "Explicitly generates the detekt baseline file for existing violations."
  classpath = detektCli
  mainClass.set("io.gitlab.arturbosch.detekt.cli.Main")
  doFirst { detektBaseline.asFile.parentFile.mkdirs() }
  argumentProviders.add(
    CommandLineArgumentProvider {
      listOf(
        "--input",
        detektInputs,
        "--excludes",
        "**/build/**",
        "--config",
        detektConfig.asFile.absolutePath,
        "--create-baseline",
        "--baseline",
        detektBaseline.asFile.absolutePath,
        "--plugins",
        detektPlugins.files.joinToString(",") { pluginFile -> pluginFile.absolutePath },
      )
    },
  )
}

val archScript = layout.projectDirectory.file("tools/check_architecture.py")
val archConfig = layout.projectDirectory.file("config/architecture/rules.json")

tasks.register<Exec>("architectureCheck") {
  group = "verification"
  description = "Runs non-mutating static architectural boundary checks."
  val reportDir = layout.buildDirectory.dir("reports/architecture").get().asFile
  val mainRoot = layout.projectDirectory.dir("app/src/main/java").asFile
  val testRoot = layout.projectDirectory.dir("app/src/test/java").asFile
  val testSharedRoot = layout.projectDirectory.dir("app/src/testShared/java").asFile
  val androidTestRoot = layout.projectDirectory.dir("app/src/androidTest/java").asFile
  val demoRoot = layout.projectDirectory.dir("app/src/storageCheck/java").asFile
  val demoTestRoot = layout.projectDirectory.dir("app/src/testStorageCheck/java").asFile
  val textReport = reportDir.resolve("architecture-check.txt")
  val jsonReport = reportDir.resolve("architecture-check.json")
  val pythonExecutable = providers.environmentVariable("PYTHON3").orElse("python3").get()

  inputs.file(archScript)
  inputs.file(archConfig)
  inputs.dir(mainRoot)
  inputs.dir(testRoot)
  inputs.dir(testSharedRoot)
  inputs.dir(androidTestRoot)
  inputs.dir(demoRoot)
  inputs.dir(demoTestRoot)
  outputs.file(textReport)
  outputs.file(jsonReport)

  doFirst { reportDir.mkdirs() }
  commandLine(
    pythonExecutable,
    archScript.asFile.absolutePath,
    "--main-root",
    mainRoot.absolutePath,
    "--config",
    archConfig.asFile.absolutePath,
    "--extra-legacy-root",
    testRoot.absolutePath,
    "--extra-legacy-root",
    testSharedRoot.absolutePath,
    "--extra-legacy-root",
    androidTestRoot.absolutePath,
    "--extra-legacy-root",
    demoRoot.absolutePath,
    "--extra-legacy-root",
    demoTestRoot.absolutePath,
    "--report",
    textReport.absolutePath,
    "--json-report",
    jsonReport.absolutePath,
    "--fail-on-unused-exceptions",
  )
}

tasks.register("qualityCheck") {
  group = "verification"
  description =
    "Runs non-mutating code quality checks: ktlintCheck, detektCheck, architectureCheck, and :app:lintDebug."
  dependsOn("ktlintCheck", "detektCheck", "architectureCheck", ":app:lintDebug")
}
