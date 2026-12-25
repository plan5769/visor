pluginManagement {
    includeBuild("build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

// Auto-fetch sherpa-onnx AAR into third_party/m2 (keeps CI workflows untouched).
run {
    val ver = "1.12.40"
    val repoDir = file("third_party/m2/com/k2fsa/sherpa/onnx/sherpa-onnx/$ver")
    val aar = java.io.File(repoDir, "sherpa-onnx-$ver.aar")
    val pom = java.io.File(repoDir, "sherpa-onnx-$ver.pom")
    fun valid(f: java.io.File): Boolean = f.isFile && f.length() > 0L && runCatching {
        java.util.zip.ZipFile(f).use { z ->
            z.getEntry("classes.jar") != null && z.getEntry("jni/arm64-v8a/libsherpa-onnx-jni.so") != null
        }
    }.getOrDefault(false)
    if (!valid(aar)) {
        repoDir.mkdirs()
        val tmp = java.io.File(repoDir, "${aar.name}.tmp")
        val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$ver/${aar.name}"
        var ok = false
        var lastErr: Exception? = null
        for (attempt in 1..4) {
            try {
                println("Downloading ${aar.name} (attempt $attempt)...")
                var cur = java.net.URI(url)
                var got = false
                for (hop in 1..6) {
                    val c = (cur.toURL().openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        connectTimeout = 15_000
                        readTimeout = 180_000
                        setRequestProperty("User-Agent", "visor-build")
                    }
                    try {
                        val code = c.responseCode
                        if (code in 300..399) {
                            val loc = c.getHeaderField("Location")?.trim() ?: error("Empty redirect ($code)")
                            cur = cur.resolve(loc)
                        } else if (code in 200..299) {
                            c.inputStream.use { inp -> tmp.outputStream().use { out -> inp.copyTo(out, 65536) } }
                            got = true
                            break
                        } else {
                            error("HTTP $code from $cur")
                        }
                    } finally {
                        c.disconnect()
                    }
                }
                check(got) { "Too many redirects" }
                check(valid(tmp)) { "Invalid downloaded AAR" }
                if (aar.exists()) aar.delete()
                check(tmp.renameTo(aar)) { "Failed to move ${tmp.name}" }
                ok = true
                break
            } catch (e: Exception) {
                tmp.delete()
                lastErr = e
                if (attempt < 4) Thread.sleep(2000L * attempt)
            }
        }
        check(ok) { "Failed to fetch ${aar.name}: ${lastErr?.message}" }
    }
    if (!pom.isFile || pom.length() == 0L) {
        repoDir.mkdirs()
        pom.writeText(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\n" +
                "  <modelVersion>4.0.0</modelVersion>\n" +
                "  <groupId>com.k2fsa.sherpa.onnx</groupId>\n" +
                "  <artifactId>sherpa-onnx</artifactId>\n" +
                "  <version>$ver</version>\n" +
                "  <packaging>aar</packaging>\n" +
                "</project>\n",
        )
    }
} // ensureSherpaOnnx

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
            }
        }
        mavenCentral()
        maven {
            url = file("third_party/m2").toURI()
            content {
                includeGroup("com.k2fsa.sherpa.onnx")
            }
        }
    }
}

rootProject.name = "visor"

// The VDK (github.com/macedonga/visor-kit), built from source while it sits next to this repo, so a change to its
// contract and Visor's side of it build together. Without it, the release on Maven Central.
if (file("../visor-kit/settings.gradle.kts").exists()) includeBuild("../visor-kit")

apply(from = "gradle/pins.settings.gradle.kts")

include(":app")

include(":core:protocol")
include(":core:transport")
include(":core:session")
include(":core:identity")
include(":core:connection")
include(":core:media")
include(":core:settings")
include(":core:assistant")
include(":core:design")

