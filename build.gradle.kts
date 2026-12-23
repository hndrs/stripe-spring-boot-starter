plugins {
    kotlin("jvm") version "2.4.21" apply false
    id("org.sonarqube") version "7.6.0.18749"
}

sonar {
    properties {
        property("sonar.projectKey", "hndrs_stripe-spring-boot-starter")
        property("sonar.organization", "hndrs")
        property("sonar.host.url", "https://sonarcloud.io")
    }
}

subprojects {
    group = "io.hndrs"
    version = if (providers.gradleProperty("release").isPresent) "2.0.0" else "2.0.0-SNAPSHOT"
    repositories { mavenCentral() }
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "jacoco")
    extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    extensions.configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    tasks.withType<JavaCompile>().configureEach { options.release.set(17) }
    tasks.withType<Test>().configureEach { useJUnitPlatform() }
    tasks.withType<JacocoReport>().configureEach { reports.xml.required.set(true) }
    dependencies {
        "testImplementation"(platform("io.kotest:kotest-bom:6.3.0"))
        "testImplementation"("io.kotest:kotest-runner-junit5")
        "testImplementation"("io.kotest:kotest-assertions-core")
        "testImplementation"(platform("org.junit:junit-bom:6.0.3"))
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }
    if (name != "sample") {
        apply(plugin = "maven-publish")
        apply(plugin = "signing")
        extensions.configure<JavaPluginExtension> { withSourcesJar(); withJavadocJar() }
        val snapshot = version.toString().endsWith("SNAPSHOT")
        val moduleName = project.name
        val publication = extensions.getByType<PublishingExtension>().run {
            repositories.maven {
                url = uri(if (snapshot)
                    "https://maven.pkg.github.com/hndrs/stripe-spring-boot-starter"
                else providers.gradleProperty("releaseRepository").getOrElse("https://oss.sonatype.org/service/local/staging/deploy/maven2"))
                credentials {
                    username = System.getenv(if (snapshot) "GITHUB_ACTOR" else "SONATYPE_USER")
                    password = System.getenv(if (snapshot) "GITHUB_TOKEN" else "SONATYPE_PASSWORD")
                }
            }
            publications.create<MavenPublication>("library") {
                from(components["java"])
                pom {
                    val homepage = "https://github.com/hndrs/stripe-spring-boot-starter"
                    name.set(moduleName)
                    description.set("Stripe integration for Kotlin, Ktor and Spring Boot")
                    url.set(homepage)
                    licenses { license { name.set("MIT License"); url.set("$homepage/blob/main/LICENSE") } }
                    developers { developer { id.set("marvinschramm"); name.set("Marvin Schramm") } }
                    contributors { contributor { name.set("Kevin Joffe") } }
                    scm { url.set(homepage); connection.set("scm:git:$homepage.git") }
                }
            }
        }
        System.getenv("SIGNING_KEY")?.let { key ->
            extensions.configure<SigningExtension> {
                useInMemoryPgpKeys(key.replace("\\n", "\n"), System.getenv("SIGNING_PASSWORD"))
                sign(publication)
            }
        }
    }
}
