// Platform-neutral sync engine: no Android dependencies, so it is unit- and
// contract-tested on the JVM and wrapped unchanged by the Android app.
plugins { kotlin("jvm") }

kotlin { jvmToolchain(21) }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(21)) } }
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}
tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation("org.xerial:sqlite-jdbc:3.46.1.3")
    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // Contract tests run only when a TEST Memos instance is supplied.
    listOf("MEMOS_TEST_URL", "MEMOS_TEST_TOKEN", "MEMOS_TEST_USER", "MEMOS_TEST_PASSWORD", "MEMOS_PHONE_URL", "MEMOS_PHONE_TOKEN", "MEMOS_TEST_LONG_MEMO", "MEMOS_TEST_IMAGE_MEMO", "MEMOS_TEST_SPACE_MEMBER", "MEMOS_TEST_PINNED", "MEMOS_TEST_SERVER_ROLE", "MEMOS_RELEASE_BASE", "MEMOS_SELFTEST_URL", "MEMOS_SELFTEST_TOKEN", "MEMOS_REBUILD_FROM", "MEMOS_REBUILD_TO", "MEMOS_TEST_CURRENT", "MEMOS_TEST_PREVIOUS").forEach { k -> System.getenv(k)?.let { environment(k, it) } }
    testLogging { events("passed", "skipped", "failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
