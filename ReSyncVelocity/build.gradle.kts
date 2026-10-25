plugins {
    id("java")
}

group = "restudio.resync"
version = providers.gradleProperty("releaseVersion").getOrElse("1.3.0")

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    implementation(project(":ReSyncCore"))
    implementation("org.xerial:sqlite-jdbc:3.53.2.0")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("org.java-websocket:Java-WebSocket:1.5.7") {
        exclude(group = "org.slf4j")
    }
    compileOnly("com.velocitypowered:velocity-api:3.5.0-SNAPSHOT")
    annotationProcessor("com.velocitypowered:velocity-api:3.5.0-SNAPSHOT")
    testImplementation("com.velocitypowered:velocity-api:3.5.0-SNAPSHOT")
    testImplementation("org.junit.jupiter:junit-jupiter:6.0.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.0.3")
}

tasks.test {
    useJUnitPlatform()
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

tasks {
    jar {
        archiveClassifier.set("component")
    }
}

val generatedVersion = layout.buildDirectory.dir("generated/sources/resyncVersion/java")
val generateReSyncVersion by tasks.registering {
    inputs.property("releaseVersion", project.version.toString())
    outputs.dir(generatedVersion)
    doLast {
        val value = project.version.toString()
        require(value.matches(Regex("[A-Za-z0-9.+-]+")))
        val output = generatedVersion.get().file("restudio/resync/velocity/ReSyncVersion.java").asFile
        output.parentFile.mkdirs()
        output.writeText("package restudio.resync.velocity; public final class ReSyncVersion { public static final String VALUE = \"$value\"; }")
    }
}
sourceSets.main { java.srcDir(generatedVersion) }
tasks.compileJava { dependsOn(generateReSyncVersion) }
