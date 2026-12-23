plugins { application }
application { mainClass.set("io.hndrs.stripe.sample.StripeWebhookApplicationKt") }
dependencies {
    implementation(libs.stripe.java)
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.1"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation(project(":stripe-spring-boot-starter"))
}
