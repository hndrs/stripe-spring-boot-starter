plugins { `java-library` }

dependencies {
    compileOnly(libs.stripe.java)
    testImplementation(libs.stripe.java)
    api(project(":stripe-kotlin"))
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.1"))
    implementation("org.springframework.boot:spring-boot-autoconfigure")
    implementation("org.springframework:spring-web")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    implementation(kotlin("reflect"))
    testImplementation("org.springframework.boot:spring-boot-test")
    testImplementation("org.assertj:assertj-core")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-webflux")
}
