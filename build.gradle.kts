plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.baselineprofile) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.detekt)
    alias(libs.plugins.ktlint)
}

allprojects {
    apply(plugin = rootProject.libs.plugins.detekt.get().pluginId)
    apply(plugin = rootProject.libs.plugins.ktlint.get().pluginId)

    detekt {
        config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
        buildUponDefaultConfig = true
        autoCorrect = false
        parallel = true
        // v1.24.0 — baseline absorbant la dette de style existante (1 153 issues au 2026-07-23),
        // même posture que `app/lint-baseline.xml`. Elle permet de rendre `detekt` BLOQUANT en CI
        // sans chantier cosmétique préalable : seules les violations NOUVELLES font échouer le
        // build. Régénérer avec `./gradlew :app:detektBaseline` uniquement après avoir résorbé
        // de la dette — jamais pour faire taire un nouveau problème.
        val projectBaseline = file("detekt-baseline.xml")
        if (projectBaseline.exists()) baseline = projectBaseline
    }

    dependencies {
        add("detektPlugins", rootProject.libs.detekt.formatting)
    }

    configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
        version.set("1.3.1")
        android.set(true)
        // First-run posture: report violations as warnings instead of failing the build. Switch
        // back to `false` once `./gradlew ktlintFormat` has been run once and committed.
        ignoreFailures.set(true)
        reporters {
            reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.PLAIN)
            reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.HTML)
        }
        filter {
            exclude("**/generated/**", "**/build/**")
        }
    }

    // Unit-test executors do not inherit the Gradle daemon heap. Leaving them on Gradle's
    // small default eventually killed a CI executor with `Java heap space` while running the
    // several-thousand-test app suite (Robolectric + MockK retain substantial classloader and
    // mock state). A 2 GB heap recycled every 100 test classes still OOMed on the GitHub
    // runner (2026-12-15, executor 9, ~4,375 tests in), so: 3 GB heap, recycle every 25
    // classes so retained state has far less room to accumulate, and a metaspace bound with
    // headroom for the Robolectric sandboxes. `maxParallelForks = 1` only limits forks
    // WITHIN one task — with `org.gradle.parallel=true` the four modules' test tasks could
    // still run four 3 GB JVMs at once next to the daemon and Kotlin daemon, so the debug
    // unit-test tasks are also ordered core -> domain -> data -> app. The smaller modules
    // finish quickly; the app suite dominates either way.
    val orderedTestProjects = listOf(":core", ":domain", ":data", ":app")
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        minHeapSize = "512m"
        maxHeapSize = "3g"
        forkEvery = 25
        maxParallelForks = 1
        jvmArgs("-XX:MaxMetaspaceSize=768m", "-XX:+UseG1GC")
        if (name == "testDebugUnitTest") {
            orderedTestProjects
                .takeWhile { it != project.path }
                .forEach { mustRunAfter("$it:testDebugUnitTest") }
        }
    }
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}
