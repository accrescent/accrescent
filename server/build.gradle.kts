// SPDX-FileCopyrightText: © 2025 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

import app.accrescent.server.build.ApkAttr
import app.accrescent.server.build.ApkSetAttr
import app.accrescent.server.build.ApkSetNameAttr
import com.android.build.api.attributes.BuildTypeAttr
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    application
    alias(libs.plugins.detekt)
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.protobuf)
    id("app.accrescent.server.build.apk-attributes")
    id("app.accrescent.server.build.apk-set-attributes")
}

val testApkSets = configurations.create("testApkSets") {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes.attribute(ApkSetAttr.ATTRIBUTE, objects.named(ApkSetAttr::class, ApkSetAttr.PRESENT))
    attributes.attribute(BuildTypeAttr.ATTRIBUTE, objects.named(BuildTypeAttr::class, "release"))
}

val testApks = configurations.create("testApks") {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes.attribute(ApkAttr.ATTRIBUTE, objects.named(ApkAttr::class, ApkAttr.PRESENT))
    attributes.attribute(BuildTypeAttr.ATTRIBUTE, objects.named(BuildTypeAttr::class, "release"))
}

val runtimeLogging = configurations.create("runtimeLogging") {
    isCanBeResolved = false
    isCanBeConsumed = false
}
configurations.runtimeClasspath {
    extendsFrom(runtimeLogging)
}

dependencies {
    implementation(platform(libs.google.cloud.libraries.bom))
    implementation(libs.apksig)
    implementation(libs.appstore.api.grpc.kotlin)
    implementation(libs.arrow.core)
    implementation(libs.binary.resources)
    implementation(libs.bundletool)
    runtimeOnly(libs.cloud.sql.postgres.socket.factory)
    implementation(libs.console.api.grpc.kotlin)
    implementation(libs.flyway.database.postgresql)
    implementation(libs.google.cloud.pubsub)
    implementation(libs.google.cloud.secretmanager)
    implementation(libs.google.cloud.storage)
    implementation(libs.h2)
    implementation(libs.jena.iri3986)
    implementation(libs.postgresql.jdbc)
    implementation(libs.protobuf.java)
    implementation(libs.protobuf.kotlin)
    implementation(libs.protovalidate)
    implementation(libs.slf4j.api)
    implementation(libs.smallrye.config.core)
    implementation(libs.vertx.auth.oauth2)
    implementation(libs.vertx.grpcio.server)
    implementation(libs.vertx.jdbc.client)
    implementation(libs.vertx.lang.kotlin.coroutines)
    runtimeLogging(libs.jboss.logmanager)
    runtimeLogging(libs.slf4j.jboss.logmanager)
    detektPlugins(project(":server:detekt-rules"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.commons.compress)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.rest.assured)
    testImplementation(libs.testcontainers.postgresql)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.kotlin.reflect)
    testRuntimeOnly(libs.slf4j.nop)
    testApkSets("app.accrescent.server.testdata:android-app-low-target-sdk")
    testApkSets("app.accrescent.server.testdata:android-app-valid")
    testApks("app.accrescent.server.testdata:android-app-signing")
}

application {
    mainClass = "app.accrescent.server.MainKt"
    applicationDefaultJvmArgs = listOf("-Djava.util.logging.manager=org.jboss.logmanager.LogManager")
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

// Ensure SmallRye Config picks up .env files in the repository root in development
tasks.run {
    workingDir = rootDir
}

tasks.withType<Test> {
    useJUnitPlatform()
    systemProperty("junit.jupiter.execution.parallel.enabled", "true")
    systemProperty("junit.jupiter.execution.parallel.mode.default", "concurrent")
    systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")
}

// Build the test data and expose each artifact's path to tests as a system property: APK sets as
// "testdata.apkset.<name>.path" (where <name> is the APK set's ApkSetNameAttr value), and
// individual APKs as "testdata.apk.<name>.path" (where <name> is the APK's file name without
// extension).
tasks.test {
    useJUnitPlatform {
        excludeTags("integration")
    }

    inputs.files(testApkSets)
    inputs.files(testApks)

    doFirst {
        testApkSets.incoming.artifacts.forEach { artifact ->
            val name = artifact.variant.attributes.getAttribute(ApkSetNameAttr.ATTRIBUTE)!!
            systemProperty("testdata.apkset.$name.path", artifact.file.absolutePath)
        }
        testApks.incoming.artifacts.forEach { artifact ->
            systemProperty("testdata.apk.${artifact.file.nameWithoutExtension}.path", artifact.file.absolutePath)
        }
    }
}

// Register integration test task
tasks.register<Test>("integrationTest") {
    description = "Runs integration tests which require external services."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("integration")
    }

    val propertiesFile = rootProject.layout.projectDirectory.file("integration-test.properties")
    providers.fileContents(propertiesFile).asText.orNull?.let { text ->
        val fileProperties = Properties().apply { load(text.reader()) }
        systemProperties(fileProperties.mapKeys { "integrationTest.${it.key}" })
    }
    systemProperties(providers.gradlePropertiesPrefixedBy("integrationTest.").get())
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        javaParameters = true
    }
}

protobuf {
    protoc {
        artifact = libs.protoc.get().toString()
    }
    generateProtoTasks {
        all().configureEach {
            builtins {
                create("kotlin")
            }
        }
    }
}

// Only our custom rules from the detekt-rules project run; detekt's bundled rule sets are disabled.
// The unsafe-JDBC-method rule needs type resolution, so it only runs in the detektMain/detektTest
// tasks (which provide a compile classpath), not the classpath-less plain `detekt` task.
detekt {
    config.setFrom(layout.projectDirectory.file("config/detekt/detekt.yml"))
    disableDefaultRuleSets = true
}
tasks.register("lint") {
    dependsOn(tasks.named("detektMain"))
    dependsOn(tasks.named("detektTest"))
}
