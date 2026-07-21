plugins {
    kotlin("jvm") version "2.3.10" apply false
    kotlin("plugin.serialization") version "2.3.10" apply false
    id("io.ktor.plugin") version "3.5.1" apply false
}

allprojects {
    group = "io.knowledgebase"
    version = "0.1.0"
}
