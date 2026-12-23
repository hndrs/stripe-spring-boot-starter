rootProject.name = "stripe-integration"
include("stripe-kotlin", "stripe-spring-boot-starter", "sample")
project(":stripe-spring-boot-starter").projectDir = file("starter")
