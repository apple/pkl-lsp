/*
 * Copyright © 2024-2026 Apple Inc. and the Pkl project authors. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.*
import kotlin.io.path.absolutePathString
import org.apache.tools.ant.filters.ReplaceTokens
import org.gradle.internal.extensions.stdlib.capitalized
import org.gradle.kotlin.dsl.support.serviceOf
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  application
  idea
  `maven-publish`
  signing
  zig
  alias(libs.plugins.kotlin)
  alias(libs.plugins.kotlinPowerAsserts)
  alias(libs.plugins.kotlinSerialization)
  alias(libs.plugins.shadow)
  alias(libs.plugins.spotless)
  alias(libs.plugins.nexusPublish)
  pklJavaExecutable
  pklNativeExecutable
  pklSourceBundle
}

val buildInfo = project.extensions.getByType<BuildInfo>()

repositories {
  mavenCentral()

  // for pkl-messaging
  // Remove me when Pkl is bumped to 0.34
  maven {
    name = "Maven Portal Snapshots"
    url = URI("https://central.sonatype.com/repository/maven-snapshots/")
  }
}

java {
  sourceCompatibility = JavaVersion.toVersion(buildInfo.jdkTargetVersion)
  toolchain { languageVersion = JavaLanguageVersion.of(buildInfo.jdkVersion) }
}

kotlin {
  compilerOptions { jvmTarget = JvmTarget.fromTarget(buildInfo.jdkTargetVersion.toString()) }
}

tasks.withType<JavaCompile>().configureEach { options.release = buildInfo.jdkTargetVersion }

configurations { all { resolutionStrategy { failOnDynamicVersions() } } }

val pklCli: Configuration = configurations.create("pklCli")

val stagedShadowJar: Configuration = configurations.create("stagedShadowJar")

val pklStdlibFiles: Configuration = configurations.create("pklStdlibFiles")

val nativeLibDir = layout.buildDirectory.dir("generated/libs/native/")
val treeSitterPklRepoDir = layout.buildDirectory.dir("repos/tree-sitter-pkl")
val treeSitterRepoDir = layout.buildDirectory.dir("repos/tree-sitter")
val reachabilityMetadataDir = layout.buildDirectory.dir("generated/reachability-metadata")

val dummy: SourceSet = sourceSets.create("dummy")

val commons: SourceSet = sourceSets.create("commons")

val devLauncher: SourceSet =
  sourceSets.create("devLauncher") {
    // use test {compile,runtime}Classpath because it has the pkl stdlib
    // important that main output is first because of monkey-patched jtreesitter
    compileClasspath = sourceSets.main.get().output + sourceSets.test.get().compileClasspath
    runtimeClasspath =
      output + sourceSets.main.get().output + sourceSets.test.get().runtimeClasspath
  }

val simpleClientRunner: SourceSet =
  sourceSets.create("simpleClientRunner") {
    compileClasspath += sourceSets.main.get().output
    compileClasspath += commons.output
    compileClasspath += sourceSets.main.get().compileClasspath

    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += commons.output
    runtimeClasspath += sourceSets.main.get().runtimeClasspath
  }

val externalReaderFixture: SourceSet =
  sourceSets.create("externalReaderFixture") {
    compileClasspath += sourceSets.main.get().output
    compileClasspath += sourceSets.main.get().compileClasspath

    runtimeClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().runtimeClasspath
  }

val externalReaderFixtureArgfile = layout.buildDirectory.file("externalReaderFixture/java.argfile")

val buildExternalReaderFixture =
  tasks.register("buildExternalReaderFixture") {
    group = "build"
    description = "Builds the external reader fixture, and writes the java argfile that runs it."
    dependsOn(externalReaderFixture.classesTaskName)
    inputs.files(externalReaderFixture.runtimeClasspath)
    outputs.file(externalReaderFixtureArgfile)
    doLast {
      // Argfile syntax: arguments are separated by whitespace; quoted values can contain spaces,
      // and use `\` as the escape character.
      fun quote(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
      val argfile = externalReaderFixtureArgfile.get().asFile
      argfile.parentFile.mkdirs()
      argfile.writeText(
        listOf(
            "-cp",
            quote(externalReaderFixture.runtimeClasspath.asPath),
            "org.pkl.lsp.externalreader.fixture.ExternalReaderFixtureKt",
          )
          .joinToString("\n", postfix = "\n")
      )
    }
  }

val reflectionMetadataGenerator: SourceSet =
  sourceSets.create("reflectionMetadataGenerator") {
    compileClasspath += sourceSets.main.get().output
    compileClasspath += sourceSets.main.get().compileClasspath

    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().runtimeClasspath
  }

sourceSets.test {
  compileClasspath += commons.output
  runtimeClasspath += commons.output
}

dependencies {
  implementation(kotlin("reflect"))
  implementation(libs.clikt)
  implementation(libs.lsp4j)
  implementation(libs.kotlinxSerializationJson)
  implementation(libs.jspecify) // used by jtreesitter
  implementation(libs.jtreesitter)
  implementation(libs.pklFormatter)
  implementation(libs.pklMessaging)
  implementation(libs.flexmarxJava)
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
  testImplementation(libs.assertJ)
  testImplementation(libs.junitJupiter)
  testImplementation(libs.junitEngine)

  pklStdlibFiles(libs.pklStdlib)
  // comes from the downloaded artifact in GitHub Actions
  stagedShadowJar(tasks.shadowJar.get().outputs.files)
  pklCli(
    "org.pkl-lang:pkl-cli-${buildInfo.os.simpleName}-${buildInfo.arch.simpleName}:${libs.versions.pkl.get()}"
  )
  nativeImageClasspath(files(reachabilityMetadataDir))
  add("reflectionMetadataGeneratorImplementation", libs.classgraph)
  add("commonsApi", libs.lsp4j)

  constraints { implementation(libs.gson) }
  constraints { add("commonsApi", libs.gson) }
}

val configurePklCliExecutable =
  tasks.register("configurePklCliExecutable") {
    // declare output file for up-to-date checking
    val outputFile = layout.buildDirectory.file("configurePklCliExecutable/output.txt")
    outputs.file(outputFile)

    doLast {
      pklCli.singleFile.setExecutable(true)
      outputFile.get().asFile.writeText("OK")
    }
  }

tasks.jar {
  manifest {
    attributes("Main-Class" to "org.pkl.lsp.cli.Main", "Enable-Native-Access" to "ALL-UNNAMED")
  }
}

application { mainClass = "org.pkl.lsp.cli.Main" }

executable {
  mainClass = "org.pkl.lsp.cli.Main"
  name = "pkl-lsp"
  javaName = "pkl-lsp"
  documentationName = "Pkl LSP"
  publicationName = "pkl-lsp"
  javaPublicationName = "pkl-lsp-java"
  website = "https://pkl-lang.org/lsp/current/index.html"
}

val generateReachabilityMetadataUsingTracingAgent =
  tasks.register<JavaExec>("generateReachabilityMetadataUsingTracingAgent") {
    group = "build"

    // The native-image-agent requires GraalVM's java, not a regular JDK.
    val graalVm =
      if (buildInfo.arch == Target.Arch.AMD64) buildInfo.graalVmAmd64 else buildInfo.graalVmAarch64
    dependsOn(
      if (buildInfo.arch == Target.Arch.AARCH64) ":installGraalVmAarch64"
      else ":installGraalVmAmd64"
    )

    executable(
      graalVm.baseDir
        .resolve("bin")
        .resolve(if (buildInfo.os.isWindows) "java.exe" else "java")
        .absolutePath
    )
    val outputDir = layout.buildDirectory.file("generateReachabilityMetadataUsingTracingAgent")
    val outputFile = outputDir.map { it.asFile.resolve("reachability-metadata.json") }
    outputs.file(outputFile)

    classpath = simpleClientRunner.runtimeClasspath
    mainClass = "org.pkl.lsp.simpleclientrunner.Main"

    jvmArgumentProviders.add(
      CommandLineArgumentProvider {
        buildList {
          add(
            "-agentlib:native-image-agent=config-output-dir=${outputDir.get().asFile.absolutePath}"
          )
          add("--enable-native-access=ALL-UNNAMED")
        }
      }
    )

    argumentProviders.add(
      CommandLineArgumentProvider {
        buildList {
          add(
            layout.buildDirectory.dir("tmp/generateReachabilityMetadata").get().asFile.absolutePath
          )
        }
      }
    )

    doLast {
      if (!outputFile.get().exists()) {
        throw GradleException("Did not create expected file: ${outputFile.get()}")
      }
    }
  }

val generateLsp4jReflectionMetadata =
  tasks.register<JavaExec>("generateLsp4jReflectionMetadata") {
    dependsOn(generateReachabilityMetadataUsingTracingAgent)
    group = "build"

    classpath = reflectionMetadataGenerator.runtimeClasspath
    mainClass = "org.pkl.lsp.reflectionmetadatagenerator.Main"
    val outputFile = reachabilityMetadataDir.map {
      it.file("META-INF/native-image/reachability-metadata.json")
    }
    outputs.file(outputFile)
    argumentProviders.add(
      CommandLineArgumentProvider {
        val metadataFileFromTracingAgent =
          generateReachabilityMetadataUsingTracingAgent.get().outputs.files.singleFile
        listOf(outputFile.get().asFile.absolutePath, metadataFileFromTracingAgent.absolutePath)
      }
    )
  }

/**
 * Generating traceability metadata is a two-step process:
 * 1. Run pkl-lsp using GraalVM's tracing agent to generate resources, foreign FFI metadata, and
 *    some baseline reflection metadata.
 * 2. Use classgraph to discover all DTO classes of LSP4J and write additional reflection metadata.
 *
 * We need to do step 2 because [generateReachabilityMetadataUsingTracingAgent] doesn't execute all
 * LSP endpoints, and so we can't be sure that we've added all necessary classes to the reflection
 * metadata yet.
 */
val generateReachabilityMetadata =
  tasks.register("generateReachabilityMetadata") {
    dependsOn(generateReachabilityMetadataUsingTracingAgent)
    dependsOn(generateLsp4jReflectionMetadata)
  }

tasks.withType<Test>().configureEach { jvmArgs("--enable-native-access=ALL-UNNAMED") }

tasks.test {
  dependsOn(configurePklCliExecutable)
  dependsOn(buildExternalReaderFixture)
  systemProperties["pklExecutable"] = pklCli.singleFile.absolutePath
  systemProperties["externalReaderFixtureArgfile"] =
    externalReaderFixtureArgfile.get().asFile.absolutePath
  useJUnitPlatform {
    includeEngines(
      "junit-jupiter",
      "ParserSnippetTestsEngine",
      "DiagnosticsSnippetTestsEngine",
      "HoverSnippetTestsEngine",
    )
  }
}

tasks.withType<NativeImageBuild> { dependsOn(generateReachabilityMetadata) }

tasks.distZip { dependsOn(tasks.shadowJar) }

tasks.distTar { dependsOn(tasks.shadowJar) }

tasks.named("startScripts") { dependsOn(tasks.shadowJar) }

tasks.named("startShadowScripts") { dependsOn(tasks.jar) }

val verifyShadowJar =
  tasks.register("verifyShadowJar") {
    dependsOn(tasks.jar)
    dependsOn(tasks.shadowJar)
    inputs.files(tasks.shadowJar)

    // declare output file for up-to-date checking
    val outputFile = layout.buildDirectory.file("verifyShadowJar/output.txt")
    outputs.files(outputFile)

    group = "verification"

    doLast {
      val shadowJarFile = tasks.shadowJar.get().archiveFile.get().asFile
      val entries = zipTree(shadowJarFile).files.map { it.name }

      val nestedStdlibJars = entries.filter { it.matches(Regex("pkl-stdlib-.*\\.jar")) }
      if (nestedStdlibJars.isNotEmpty()) {
        throw GradleException("Shadow jar contains nested pkl-stdlib. File: $shadowJarFile")
      }

      val pklFiles = entries.filter { it.endsWith(".pkl") }
      if (pklFiles.isEmpty()) {
        throw GradleException("Shadow jar does not contain any .pkl files. File: $shadowJarFile")
      }
      outputFile.get().asFile.writeText("OK")
    }
  }

tasks.jar { archiveClassifier = "base" }

tasks.shadowJar {
  archiveClassifier = null
  dependsOn(tasks.processResources)
  finalizedBy(verifyShadowJar)
}

val javadocDummy = tasks.register<Javadoc>("javadocDummy") { source = dummy.allJava }

// create a dummy javadoc jar to make maven central happy
val javadocJar =
  tasks.register<Jar>("javadocJar") {
    dependsOn(javadocDummy)
    archiveClassifier = "javadoc"
    from(javadocDummy.map { it.destinationDir })
  }

val sourcesJar =
  tasks.register<Jar>("sourcesJar") {
    from(sourceSets.main.get().allSource)
    archiveClassifier = "sources"
  }

val execOps = project.serviceOf<ExecOperations>()

fun configureRepo(
  repo: String,
  simpleRepoName: String,
  gitTagOrCommit: Provider<String>,
  repoDir: Provider<Directory>,
): TaskProvider<Task> {
  val taskSuffix = simpleRepoName.capitalized() + "Repo"

  val cloneTask =
    tasks.register<Exec>("clone$taskSuffix") {
      onlyIf { !repoDir.get().asFile.resolve(".git").exists() }
      commandLine("git", "clone", repo, repoDir.get().asFile)
      outputs.upToDateWhen { repoDir.get().asFile.resolve(".git").exists() }
    }

  val updateTask =
    tasks.register("update$taskSuffix") {
      dependsOn(cloneTask)
      inputs.property("gitTagOrCommit", gitTagOrCommit)
      outputs.upToDateWhen {
        try {
          val headCommit =
            runCommand(
              workingDir = repoDir.get().asFile,
              command = listOf("git", "rev-parse", "HEAD"),
            )
          val targetCommit =
            runCommand(
              workingDir = repoDir.get().asFile,
              command = listOf("git", "rev-parse", "${gitTagOrCommit.get()}^{}"),
            )
          headCommit == targetCommit
        } catch (_: Throwable) {
          false
        }
      }
      doLast {
        runCommand(
          workingDir = repoDir.get().asFile,
          // need force because tree-sitter has floating `nightly` tag
          command = listOf("git", "fetch", "--tags", "origin", "--force"),
        )
        runCommand(
          workingDir = repoDir.get().asFile,
          command = listOf("git", "checkout", "-f", gitTagOrCommit.get()),
        )
      }
    }

  return tasks.register("setup$taskSuffix") {
    dependsOn(updateTask)
    outputs.dir(repoDir)
  }
}

val setupTreeSitterRepo =
  configureRepo(
    "https://github.com/tree-sitter/tree-sitter",
    "treeSitter",
    libs.versions.treeSitterRepo,
    treeSitterRepoDir,
  )

val setupTreeSitterPklRepo =
  configureRepo(
    "https://github.com/apple/tree-sitter-pkl",
    "treeSitterPkl",
    libs.versions.treeSitterPklRepo,
    treeSitterPklRepoDir,
  )

val makeTreeSitterTasks: List<TaskProvider<*>> = buildList {
  for (target in Target.entries) {
    if (target.musl) continue
    val task =
      tasks.register<Exec>(
        "makeTreeSitter${target.os.simpleName.capitalized()}${target.arch.simpleName.capitalized()}"
      ) {
        workingDir = treeSitterRepoDir.get().asFile
        dependsOn(setupTreeSitterRepo)
        configureCompile(
          target = target,
          libraryName = "tree-sitter",
          // flags taken from
          // https://github.com/tree-sitter/tree-sitter/blob/2a835ee029dca1c325e6f1c01dbce40396f6123e/Makefile#L28-L31
          includes = listOf("lib/include", "lib/src", "lib/src/wasm"),
          sources = listOf("lib/src/lib.c"),
          extraArgs =
            listOf(
              "-fvisibility=hidden",
              "-Wall",
              "-Wextra",
              "-Wpedantic",
              "-Werror=incompatible-pointer-types",
              "-D_POSIX_C_SOURCE=200112L",
              "-D_DEFAULT_SOURCE",
            ),
        )
      }
    add(task)
  }
}

val makeTreeSitter =
  tasks.register("makeTreeSitter") {
    group = "build"
    dependsOn(makeTreeSitterTasks)
  }

val makeTreeSitterPklTasks: List<TaskProvider<*>> = buildList {
  for (target in Target.entries) {
    if (target.musl) continue
    val task =
      tasks.register<Exec>(
        "makeTreeSitterPkl${target.os.simpleName.capitalized()}${target.arch.simpleName.capitalized()}"
      ) {
        dependsOn(setupTreeSitterPklRepo)
        workingDir = treeSitterPklRepoDir.get().asFile

        configureCompile(
          target = target,
          libraryName = "tree-sitter-pkl",
          includes = listOf("src"),
          sources = listOf("src/parser.c", "src/scanner.c"),
        )
      }
    add(task)
  }
}

val makeTreeSitterPkl =
  tasks.register("makeTreeSitterPkl") {
    group = "build"
    dependsOn(makeTreeSitterPklTasks)
  }

// Keep in sync with `org.pkl.lsp.treesitter.NativeLibrary.getResourcePath`
private fun resourceLibraryPath(target: Target, libraryName: String): String {
  val libraryName = target.os.getSharedLibraryName(libraryName)
  return "NATIVE/org/pkl/lsp/treesitter/${target.os.simpleName}-${target.arch.simpleName}/${libraryName}"
}

private fun Exec.configureCompile(
  target: Target,
  libraryName: String,
  includes: List<String>,
  sources: List<String>,
  extraArgs: List<String> = listOf(),
) {
  group = "build"

  dependsOn(tasks.installZig)

  val outputFile = nativeLibDir.map { it.file(resourceLibraryPath(target, libraryName)) }
  outputs.file(outputFile)
  for (dir in includes) {
    inputs.dir(workingDir.resolve(dir))
  }
  for (file in sources) {
    inputs.file(workingDir.resolve(file))
  }

  executable = buildInfo.zig.executable.absolutePathString()
  argumentProviders.add(
    CommandLineArgumentProvider {
      buildList {
        add("cc")
        add("-target")
        val targetFlagValue =
          if (target.os.isLinux) "${target.arch.zigName}-linux-gnu"
          else "${target.arch.zigName}-${target.os.simpleName}"
        add(targetFlagValue)
        for (include in includes) {
          add("-I./$include")
        }
        for (source in sources) {
          add(source)
        }
        if (buildInfo.isReleaseBuild) {
          add("-O3")
        } else {
          add("-O0")
        }
        add("-std=c11")
        add("-shared")
        add("-fPIC")
        addAll(extraArgs)
        add("-o")
        add(outputFile.get().asFile.absolutePath)
      }
    }
  )
}

tasks.processResources {
  dependsOn(makeTreeSitter)
  dependsOn(makeTreeSitterPkl)
  filesMatching("org/pkl/lsp/Release.properties") {
    filter<ReplaceTokens>(
      "tokens" to
        mapOf(
          "version" to buildInfo.pklLspVersion,
          "treeSitterVersion" to libs.versions.treeSitterRepo.get(),
          "treeSitterPklVersion" to libs.versions.treeSitterPklRepo.get(),
        )
    )
  }

  // We can't just declare a dependency on the stdlib, e.g. `implementation(libs.pklStdlib)`,
  // because the extension is `.zip` and not `.jar`.
  // This makes the shadowJar task to bundle the zip as a _nested_ file, instead of expanding its
  // contents into the shadow jar.
  //
  // To fix this, we instead copy the stdlib contents into the resources dir at build time.
  from(pklStdlibFiles.map(::zipTree))
}

// verify the built distribution in different OSes.
@Suppress("unused")
val verifyDistribution =
  tasks.register<Test>("verifyDistribution") {
    dependsOn(configurePklCliExecutable)

    testClassesDirs = tasks.test.get().testClassesDirs

    classpath =
      sourceSets.test.get().output +
        commons.output +
        stagedShadowJar +
        (configurations.testRuntimeClasspath.get() - configurations.runtimeClasspath.get())

    systemProperties["pklExecutable"] = pklCli.singleFile.absolutePath
    useJUnitPlatform { includeEngines("ParserSnippetTestsEngine", "DiagnosticsSnippetTestsEngine") }
  }

fun Test.configureNativeTest(vararg includeEngines: String) {
  inputs
    .dir("src/test/files/DiagnosticsSnippetTests/input")
    .withPropertyName("input")
    .withPathSensitivity(PathSensitivity.RELATIVE)
  inputs
    .dir("src/test/files/DiagnosticsSnippetTests/output")
    .withPropertyName("output")
    .withPathSensitivity(PathSensitivity.RELATIVE)
  testClassesDirs = files(tasks.test.get().testClassesDirs)
  classpath = tasks.test.get().classpath
  useJUnitPlatform { includeEngines(*includeEngines) }
}

val testNativeExecutableMacOS =
  tasks.register<Test>("testNativeExecutableMacOS") {
    dependsOn(tasks.assembleNativeMacOsAarch64)
    configureNativeTest(
      "MacAarch64DiagnosticsSnippetTestsEngine",
      "MacAarch64HoverSnippetTestsEngine",
    )
  }

val testNativeExecutableLinuxAmd64 =
  tasks.register<Test>("testNativeExecutableLinuxAmd64") {
    dependsOn(tasks.assembleNativeLinuxAmd64)
    configureNativeTest(
      "LinuxAmd64DiagnosticsSnippetTestsEngine",
      "LinuxAmd64HoverSnippetTestsEngine",
    )
  }

val testNativeExecutableLinuxAarch64 =
  tasks.register<Test>("testNativeExecutableLinuxAarch64") {
    dependsOn(tasks.assembleNativeLinuxAarch64)
    configureNativeTest(
      "LinuxAarch64DiagnosticsSnippetTestsEngine",
      "LinuxAarch64HoverSnippetTestsEngine",
    )
  }

val testNativeExecutableWindows =
  tasks.register<Test>("testNativeExecutableWindows") {
    dependsOn(tasks.assembleNativeWindowsAmd64)
    configureNativeTest(
      "WindowsAmd64DiagnosticsSnippetTestsEngine",
      "WindowsAmd64HoverSnippetTestsEngine",
    )
  }

tasks.testNativeMacOsAarch64 { dependsOn(testNativeExecutableMacOS) }

tasks.testNativeLinuxAmd64 { dependsOn(testNativeExecutableLinuxAmd64) }

tasks.testNativeLinuxAarch64 { dependsOn(testNativeExecutableLinuxAarch64) }

tasks.testNativeWindowsAmd64 { dependsOn(testNativeExecutableWindows) }

sourceSets { main { resources { srcDirs(nativeLibDir) } } }

private val licenseHeader =
  """
  /*
   * Copyright © ${'$'}YEAR Apple Inc. and the Pkl project authors. All rights reserved.
   *
   * Licensed under the Apache License, Version 2.0 (the "License");
   * you may not use this file except in compliance with the License.
   * You may obtain a copy of the License at
   *
   *     https://www.apache.org/licenses/LICENSE-2.0
   *
   * Unless required by applicable law or agreed to in writing, software
   * distributed under the License is distributed on an "AS IS" BASIS,
   * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
   * See the License for the specific language governing permissions and
   * limitations under the License.
   */
  """
    .trimIndent()

val originalRemoteName = System.getenv("PKL_ORIGINAL_REMOTE_NAME") ?: "origin"

spotless {
  ratchetFrom = "$originalRemoteName/main"
  kotlinGradle {
    ktfmt(libs.versions.ktfmt.get()).googleStyle()
    targetExclude("**/generated/**", "**/build/**")
    licenseHeader(licenseHeader, "([a-zA-Z]|@file|//)")
    target("*.kts", "buildSrc/**/*.kts")
  }
  kotlin {
    ktfmt(libs.versions.ktfmt.get()).googleStyle()
    licenseHeader(licenseHeader)
  }
}

nexusPublishing {
  repositories {
    sonatype {
      nexusUrl = uri("https://ossrh-staging-api.central.sonatype.com/service/local/")
      snapshotRepositoryUrl = uri("https://central.sonatype.com/repository/maven-snapshots/")
    }
  }
}

publishing {
  publications {
    create<MavenPublication>("pklLsp") {
      artifact(stagedShadowJar.singleFile) {
        classifier = null
        extension = "jar"
      }
      artifact(javadocJar.flatMap { it.archiveFile }) { classifier = "javadoc" }
      artifact(sourcesJar.flatMap { it.archiveFile }) { classifier = "sources" }
      pom {
        name.set("pkl-lsp")
        url.set("https://github.com/apple/pkl-lsp")
        description.set(
          """
          CLI for the Pkl Language Server.
          Requires Java ${buildInfo.jdkTargetVersion} or higher.
          """
            .trimIndent()
        )
        licenses {
          license {
            name = "Apache 2.0"
            url = "https://github.com/apple/pkl-lsp/blob/main/LICENSE.txt"
          }
        }
        developers {
          developer {
            id.set("pkl-authors")
            name.set("The Pkl Authors")
            email.set("pkl-oss@group.apple.com")
          }
        }
        scm {
          connection.set("scm:git:git://github.com/apple/pkl-lsp.git")
          developerConnection.set("scm:git:ssh://github.com/apple/pkl-lsp.git")
          url.set(
            "https://github.com/apple/pkl-lsp/tree/${if (buildInfo.isReleaseBuild) version else "main"}"
          )
        }
        issueManagement {
          system.set("GitHub Issues")
          url.set("https://github.com/apple/pkl-lsp/issues")
        }
        ciManagement {
          system.set("Circle CI")
          url.set("https://app.circleci.com/pipelines/github/apple/pkl-lsp")
        }
      }
    }
  }
}

signing {
  // provided as env vars `ORG_GRADLE_PROJECT_signingKey` and `ORG_GRADLE_PROJECT_signingPassword`
  // in CI.
  val signingKey =
    (findProperty("signingKey") as String?)?.let {
      Base64.getDecoder().decode(it).toString(StandardCharsets.US_ASCII)
    }
  val signingPassword = findProperty("signingPassword") as String?
  if (signingKey != null && signingPassword != null) {
    useInMemoryPgpKeys(signingKey, signingPassword)
  }
  sign(publishing.publications["pklLsp"])
}
