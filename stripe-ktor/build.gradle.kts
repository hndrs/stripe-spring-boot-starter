plugins { `java-library` }

dependencies {
    api(project(":stripe-kotlin"))
    api(libs.ktor.server.core)
    compileOnly(libs.stripe.java)
    testImplementation(libs.stripe.java)
    testImplementation(libs.ktor.server.test.host)
}
