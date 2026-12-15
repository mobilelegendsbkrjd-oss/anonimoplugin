import com.android.build.gradle.BaseExtension
import com.lagradost.cloudstream3.gradle.CloudstreamExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
import org.gradle.api.tasks.testing.Test

buildscript {
    repositories {
        google()
        // Espejo oficial de Maven Central en Google Cloud Storage. Se consulta
        // primero para evitar los HTTP 429 del endpoint principal en Actions.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        // Shitpack repo which contains our tools and dependencies
        maven("https://jitpack.io")
    }

    dependencies {
        classpath("com.android.tools.build:gradle:8.7.3")
        // Cloudstream gradle plugin which makes everything work and builds plugins
        classpath("com.github.recloudstream.gradle:gradle:81b1d424d")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.0")
    }
}

allprojects {
    repositories {
        google()
        // Espejo oficial de Maven Central en Google Cloud Storage. Se consulta
        // primero para evitar los HTTP 429 del endpoint principal en Actions.
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        maven("https://jitpack.io")
    }
}

fun Project.cloudstream(configuration: CloudstreamExtension.() -> Unit) = extensions.getByName<CloudstreamExtension>("cloudstream").configuration()

fun Project.android(configuration: BaseExtension.() -> Unit) = extensions.getByName<BaseExtension>("android").configuration()

// Una sola version para todos los modulos.
//
// PLUGIN_VERSION es el valor que fija el workflow: el numero de la ejecucion
// o, si ya hay una version mayor publicada, el siguiente. Asi la version nunca
// retrocede aunque la publicacion anterior se hiciera a mano.
// GITHUB_RUN_NUMBER es el respaldo cuando se compila en GitHub sin pasar por el
// workflow; en local se usa 1 para no tocar contadores manuales.
val automaticPluginVersion =
    System.getenv("PLUGIN_VERSION")?.toIntOrNull()
        ?: System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()?.coerceAtLeast(1)
        ?: 1

// Cada modulo usa el mismo test funcional compartido. El verificador Node ya
// reproduce la logica contra los sitios reales y funciona tanto en Windows
// como en el runner Linux de GitHub Actions.
val verifierByModule = mapOf(
    "AnimeOnlineProvider" to "animeonline",
    "CinecalidadProvider" to "cinecalidad",
    "FlixCornProvider" to "flixcorn",
    "FlixLatamProvider" to "flixlatam",
    "GnulaProvider" to "gnula",
    "LatanimeProvider" to "latanime",
    "PelisPlusHDProvider" to "pelisplushd",
    "SeriesLanProvider" to "serieslan",
    "SoloLatinoProvider" to "sololatino",
    "VerGnulaProvider" to "gnulaone",
    "VerPeliculasUltraProvider" to "verpeliculasultra",
)

subprojects {
    // Se asigna antes de aplicar el plugin de CloudStream para que todos los
    // artefactos .cs3 y plugins.json se generen con el mismo numero.
    version = automaticPluginVersion

    apply(plugin = "com.android.library")
    apply(plugin = "kotlin-android")
    apply(plugin = "com.lagradost.cloudstream3.gradle")

    cloudstream {
        // when running through github workflow, GITHUB_REPOSITORY should contain current repository name
        setRepo(System.getenv("GITHUB_REPOSITORY") ?: "Anonimo-00/MiPlugin")
    }

    android {
        // ProviderTest.kt se comparte sin duplicar una copia por proveedor.
        sourceSets["test"].java.srcDir("../shared/src/test/kotlin")

        defaultConfig {
            minSdk = 21
            compileSdkVersion(35)
            targetSdk = 35
        }

        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_1_8
            targetCompatibility = JavaVersion.VERSION_1_8
        }

        tasks.withType<KotlinJvmCompile> {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_1_8) // Required
                freeCompilerArgs.addAll(
                    "-Xno-call-assertions",
                    "-Xno-param-assertions",
                    "-Xno-receiver-assertions"
                )
            }
        }
    }

    dependencies {
        val cloudstream by configurations
        val implementation by configurations
        val testImplementation by configurations

        // Stubs for all cloudstream classes
        cloudstream("com.lagradost:cloudstream3:pre-release")

        // These dependencies can include any of those which are added by the app,
        // but you don't need to include any of them if you don't need them.
        // https://github.com/recloudstream/cloudstream/blob/master/app/build.gradle.kts
        implementation(kotlin("stdlib")) // Adds Standard Kotlin Features
        implementation("com.github.Blatzar:NiceHttp:0.4.11") // HTTP Lib
        implementation("org.jsoup:jsoup:1.18.3") // HTML Parser
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2") // Coroutines
        // IMPORTANT: Do not bump Jackson above 2.13.1, as newer versions will
        // break compatibility on older Android devices.
        implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.13.1") // JSON Parser

        testImplementation("junit:junit:4.13.2")
    }

    tasks.withType<Test>().configureEach {
        val verifier = providers.gradleProperty("providerVerifier").orNull
            ?: verifierByModule[project.name].orEmpty()
        systemProperty("providerVerifier", verifier)
        systemProperty("projectRoot", rootProject.projectDir.absolutePath)
        testLogging {
            showStandardStreams = true
        }
    }
}

task<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}