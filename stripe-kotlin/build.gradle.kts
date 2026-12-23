plugins { `java-library` }

dependencies {
    compileOnly(libs.stripe.java)
    testImplementation(libs.stripe.java)
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
