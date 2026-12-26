import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinMultiplatform

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.maven.publish)
    alias(libs.plugins.dokka)
}


/** The specification documents `a2ui-core` needs at runtime to resolve a catalog's `${'$'}ref`s. */
val generateProtocolSchemas = embedSpecDocuments(
    taskName = "generateProtocolSchemas",
    packageName = "dev.ynagai.a2ui.core.protocol",
    objectName = "ProtocolSchemaSources",
    documents = mapOf(
        "COMMON_TYPES" to "v1_0/common_types.json",
        "AGENT_TO_RENDERER" to "v1_0/agent_to_renderer.json",
        "RENDERER_TO_AGENT" to "v1_0/renderer_to_agent.json",
        "CATALOG_DEFINITION" to "v1_0/catalog_definition.json",
    ),
)

/**
 * Catalogs the tests check against.
 *
 * The published basic catalog rather than one written for the occasion: the checker's whole job is
 * to apply what a real catalog says, and a catalog authored alongside the checker would agree with
 * it by construction. Generated into test sources rather than read from disk because the tests run
 * on Kotlin/JS and Kotlin/Wasm in a browser, where there is no disk to read.
 */
val generateCatalogFixtures = embedSpecDocuments(
    taskName = "generateCatalogFixtures",
    packageName = "dev.ynagai.a2ui.core.validation",
    objectName = "CatalogFixtures",
    documents = mapOf(
        "BASIC" to "v1_0/catalogs/basic.json",
        "TESTING" to "v1_0/catalogs/testing.json",
        // `run_tests.py`'s JSONL example, as a JSON array; see `spec/README.md`.
        "CONTACT_FORM_STREAM" to "v1_0/streams/contact_form_example.json",
    ),
)

/**
 * The specification's own conformance cases, embedded so `commonTest` can run them.
 *
 * Scanned rather than listed, so that taking a newer specification revision is a matter of
 * replacing the directory. The suite files name the schema and the catalog each one is checked
 * against, and the harness reads both from the file rather than assuming -- three of them bind the
 * `catalog.json` placeholder to the testing catalog rather than to the basic one.
 */
val generateConformanceCases = embedSpecDocuments(
    taskName = "generateConformanceCases",
    packageName = "dev.ynagai.a2ui.core.conformance",
    objectName = "ConformanceSources",
    directory = "v1_0/cases",
)

/**
 * The cross-SDK conformance suites under upstream's `conformance/core/` that this module runs: the
 * three data model suites (`data_model`, `data_deletion`, `data_model_pointers`).
 *
 * Upstream writes these in YAML. They are vendored converted to JSON -- see `spec/README.md` --
 * because the embedding task and the tests that read the result run on every target, and none of
 * them has a YAML parser.
 */
val generateCoreConformanceSuites = embedSpecDocuments(
    taskName = "generateCoreConformanceSuites",
    packageName = "dev.ynagai.a2ui.core.conformance",
    objectName = "CoreConformanceSources",
    directory = "conformance/core",
)

/**
 * What upstream's Agent SDK builders must write for v1.0: the golden files under
 * `conformance/agent/builder/golden/v1_0/`. A renderer that refuses one refuses the SDK's output.
 *
 * Without named constants, since the filenames begin with a digit.
 */
val generateAgentGoldens = embedSpecDocuments(
    taskName = "generateAgentGoldens",
    packageName = "dev.ynagai.a2ui.core.conformance",
    objectName = "AgentGoldenSources",
    directory = "conformance/agent/builder",
    namedConstants = false,
)

/**
 * The `XID_Start` / `XID_Continue` tables the specification's identifier rule is defined against.
 *
 * Generated rather than approximated: `\p{XID_Start}` is not a property `Regex` supports on
 * Kotlin/Native or Kotlin/Wasm, and the `java.lang.Character` methods that would answer it are not
 * reachable from common code. See `unicode/README.md` for the database revision.
 */
val xidTables = generateXidTables(
    taskName = "generateXidTables",
    packageName = "dev.ynagai.a2ui.core.validation",
    objectName = "XidTableSources",
)

kotlin {
    explicitApi()

    // The block form, with `enabled` set: the no-argument `abiValidation()` overload is Kotlin 2.4
    // only, and on 2.3 the bare `abiValidation {}` leaves `checkKotlinAbi` SKIPPED, and a skipped
    // check exits 0 like an executed one, so the build stays green (#64). CI reads the task's
    // outcome from the build log and fails on SKIPPED (`.github/scripts/check-abi-ran.sh`, #90).
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation { enabled.set(true) }

    android {
        namespace = "dev.ynagai.a2ui.core"
        // The model module's own floor, not the drawing modules' 37: nothing here depends on
        // Compose, and its Android dependencies resolve as plain jars (`kotlinx-*-jvm`) that carry
        // no AAR metadata, so none of them asks for a floor at all (#88). See the catalog.
        compileSdk = libs.versions.android.coreCompileSdk.get().toInt()
        minSdk = libs.versions.android.minSdk.get().toInt()

        // Runs `commonTest` on the JVM against the Android variant. Without it the warning the
        // build prints is literal: **not one test had ever run on the target whose `.aar` is
        // published.** The suite was green on five targets and silent on the sixth.
        //
        // Host tests, not instrumentation: these are the tests that need no screen. The Compose UI
        // tests stay out -- `composeUiTest` is wired to the other targets, and drawing on Android
        // needs Robolectric or a device, neither of which this repository has. That gap is real
        // and is recorded in the README rather than papered over.
        withHostTest {}
    }

    jvm()

    iosArm64()
    iosSimulatorArm64()
    macosArm64()

    js { browser() }

    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs { browser() }

    sourceSets {
        /**
         * The JVM and Android halves of [platformLocaleData], which are the same code.
         *
         * Android's own locale tables are ICU's, reachable as `android.icu`, but the only thing
         * this module asks a platform for is symbols -- separators, month and weekday names,
         * currency affixes -- and `java.text.DateFormatSymbols`, `DecimalFormatSymbols` and
         * `DecimalFormat` answer that identically on both. An `android.icu` implementation would
         * be a second copy of this file that reads better tables the module never consults.
         */
        val jvmSharedMain by creating { dependsOn(commonMain.get()) }
        jvmMain.get().dependsOn(jvmSharedMain)
        androidMain.get().dependsOn(jvmSharedMain)

        /**
         * The Kotlin/JS and Kotlin/Wasm halves, which read the same `Intl` API.
         *
         * Shared despite the two targets' interop being different, because the bridge is written
         * as `js(...)` bodies returning a `String` — the one shape both compile, and the reason
         * `Intl`'s objects are flattened before they cross back into Kotlin.
         */
        val webMain by creating { dependsOn(commonMain.get()) }
        jsMain.get().dependsOn(webMain)
        wasmJsMain.get().dependsOn(webMain)

        /**
         * The three Apple targets, which share one Foundation implementation.
         *
         * Declared rather than inherited: the default hierarchy template stops being applied to a
         * project that configures any `dependsOn` edge of its own, and the two above are edges of
         * its own. So the group the template would have supplied is written out here.
         */
        val appleMain by creating { dependsOn(commonMain.get()) }
        iosArm64Main.get().dependsOn(appleMain)
        iosSimulatorArm64Main.get().dependsOn(appleMain)
        macosArm64Main.get().dependsOn(appleMain)

        commonMain {
            kotlin.srcDir(generateProtocolSchemas)
            kotlin.srcDir(xidTables)
        }
        commonTest {
            kotlin.srcDir(generateCatalogFixtures)
            kotlin.srcDir(generateConformanceCases)
            kotlin.srcDir(generateCoreConformanceSuites)
            kotlin.srcDir(generateAgentGoldens)
        }
        commonMain.dependencies {
            api(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

/**
 * Maven Central.
 *
 * `signAllPublications` rather than a conditional: an unsigned artifact is rejected by the
 * portal's validation, so making it depend on a key being present would turn a missing secret
 * into a failure at the end of a release run instead of the start of one.
 *
 * The exemption is for a `-SNAPSHOT` version, **not** for a local publish -- so at a release
 * version `publishToMavenLocal` signs too, and needs the key. Measured with no key present:
 * `-PVERSION_NAME=0.1.0-reviewprobe` fails with `signAndroidPublication FAILED / No configured
 * signatory`, while the same command at `0.1.0-reviewprobe-SNAPSHOT` succeeds with every `sign*`
 * task SKIPPED. `cd.yml` therefore passes the signing secrets to its local-publish step as
 * well, which is also what makes the fail-early property above true rather than aspirational.
 *
 * The javadoc jar is a real one. Central requires the artifact either way, and the KDoc in this
 * library carries the reasoning behind its own rules -- why the catalog walk descends where it
 * does, why a reference is restricted -- which is the part a consumer cannot re-derive from the
 * signatures.
 *
 * The sources jar is registered here rather than by `withSourcesJar(publish = true)` in the
 * `kotlin` block. Both were tried: the KMP helper registers one empty jar per target, each writing
 * to the same `-sources.jar` path the publication reads, and the publish task declares no
 * dependency on any of them -- so Gradle refuses the build for an implicit dependency it cannot
 * order. Asking the publishing plugin for it leaves one producer.
 */
mavenPublishing {
    configure(
        KotlinMultiplatform(
            javadocJar = JavadocJar.Dokka("dokkaGeneratePublicationHtml"),
            sourcesJar = true,
        ),
    )
    publishToMavenCentral()
    signAllPublications()
}
