// 许可证声明 (License): 本文件适用 RAL-1.6 (Reciprocal Attribution License 1.6 / 相互开源署名许可证 1.6)
plugins {
    java
    kotlin("jvm")
}

base {
    archivesName.set("epiphy-object-model")
}

repositories {
    maven("https://maven.aliyun.com/repository/public") { name = "AliyunPublicMirror" }
    mavenCentral()
}

dependencies {
    compileOnly(project(":epiphy-api"))

    testImplementation(project(":epiphy-api"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(17)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
}
