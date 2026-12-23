plugins { `java-library` }

dependencies {
    compileOnly(libs.stripe.java)
    testImplementation(libs.stripe.java)
    implementation("org.slf4j:slf4j-api:2.0.18")
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
