plugins { `java-library` }

val catalogue = sourceSets.create("catalogue")

dependencies {
    add(catalogue.implementationConfigurationName, libs.stripe.java)
    compileOnly(libs.stripe.java)
    testImplementation(libs.stripe.java)
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}

val generatedEvents = layout.buildDirectory.dir("generated/stripe-events")
val generateStripeEvents = tasks.register<JavaExec>("generateStripeEvents") {
    outputs.dir(generatedEvents)
    classpath = catalogue.runtimeClasspath
    mainClass.set("GenerateEventsKt")
    args(generatedEvents.get().asFile)
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir(generateStripeEvents)
}
