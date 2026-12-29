plugins {
    id("com.android.application")
    id("com.google.protobuf")
}

android {
    namespace = "com.olaha.service"
    compileSdk = 37
    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.olaha.telemetry"
        minSdk = 29
        targetSdk = 35
        versionCode = 13
        versionName = "0.4.2"
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("OLA_RELEASE_KEYSTORE")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("OLA_RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("OLA_RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("OLA_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        // Make stubbed android.jar calls (e.g. android.util.Log) no-ops in the
        // JVM unit tests; org.json comes from the test dependency below.
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    // Shared record schema / dev envelope, substituted from the ../protocol included build.
    // lazysodium-java supplies the JNA bindings (same API on Android); its
    // desktop JNA jar is excluded below in favour of JNA's Android AAR
    // (libjnidispatch.so per ABI). libsodium itself is packaged as a JNI lib in
    // app/src/main/jniLibs so SodiumJava's system-library load finds it.
    implementation("com.olaha:OlaCompanionProtocol") {
        exclude(group = "net.java.dev.jna", module = "jna")
    }
    implementation("net.java.dev.jna:jna:5.12.1@aar") { isTransitive = false }
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.google.protobuf:protobuf-javalite:4.36.2")
    implementation("com.google.protobuf:protobuf-kotlin-lite:4.36.2")
    implementation("io.grpc:grpc-okhttp:1.85.1")
    // Server transport for the local LAN sync server (shaded to avoid Netty
    // version clashes with grpc-okhttp's dependencies).
    implementation("io.grpc:grpc-netty-shaded:1.85.1")
    implementation("io.grpc:grpc-protobuf-lite:1.85.1")
    implementation("io.grpc:grpc-stub:1.85.1")
    implementation("io.grpc:grpc-kotlin-stub:1.5.0")
    implementation("com.google.zxing:core:3.5.3")

    // JVM unit tests run on the host and need the desktop JNA jar (with its
    // native dispatch library); the Android AAR only carries Android ABIs.
    testImplementation("net.java.dev.jna:jna:5.12.1") { isTransitive = false }
    testImplementation("junit:junit:4.13.2")
    // Real org.json for the JVM tests instead of the stubbed android.jar one.
    testImplementation("org.json:json:20231013")
    // In-process gRPC transport for the fake-relay integration test.
    testImplementation("io.grpc:grpc-inprocess:1.85.1")
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:4.36.2" }
    plugins {
        create("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:1.85.1" }
        create("grpckotlin") {
            artifact = "io.grpc:protoc-gen-grpc-kotlin:1.5.0:jdk8@jar"
        }
    }
    generateProtoTasks {
        all().forEach { task ->
            task.plugins {
                create("grpc") { option("lite") }
                create("grpckotlin") { option("lite") }
            }
            task.builtins {
                create("java") { option("lite") }
                create("kotlin") { option("lite") }
            }
        }
    }
}
