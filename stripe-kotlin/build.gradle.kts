plugins { `java-library` }

dependencies {
    api("com.stripe:stripe-java:35.0.0")
    implementation("com.google.code.gson:gson:2.14.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
}
