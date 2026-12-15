plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.kolektyv"
// Release builds pass -PpluginVersion=0.5.<n> (one number per build, never reused: the Marketplace refuses a version twice).
version = providers.gradleProperty("pluginVersion").getOrElse("0.5.0")

kotlin {
    jvmToolchain(21)
    // No compatibility bridges for the platform's Kotlin interfaces: with them every default method of
    // ToolWindowFactory (isApplicable, manage, getAnchor…) shows up as a deprecated / experimental API usage of the
    // plugin in the Marketplace verifier.
    compilerOptions { jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY) }
}

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        // -PlocalIde=<path>: build against an installed IDE, no SDK download (offline, scripts/verify.sh);
        // without it: the PhpStorm SDK of platformVersion is downloaded (CI)
        val localIde = providers.gradleProperty("localIde").orNull
        if (localIde.isNullOrBlank()) phpstorm(providers.gradleProperty("platformVersion")) else local(localIde)
        bundledPlugin("com.intellij.modules.jcef")   // optional at run time (kolektyv-jcef.xml): the task tabs
        // optional at run time (kolektyv-mcp.xml): the tools for the roles of the Collective on the MCP server of the IDE
        bundledPlugin("com.intellij.mcpServer")
        testBundledPlugin("com.jetbrains.php")   // the tests run the real PHP inspections and references
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
        zipSigner()   // signPlugin (Marketplace ZIP Signer); resolved only when signing
    }
    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion { sinceBuild = "263" }
    }
    buildSearchableOptions = false
    instrumentCode = false
    // Secrets come only from the environment (CI secrets or .env), never from files of the repository.
    signing {
        certificateChain = providers.environmentVariable("KOLEKTYV_PLUGIN_CERT_CHAIN")
        privateKey = providers.environmentVariable("KOLEKTYV_PLUGIN_PRIVATE_KEY")
        password = providers.environmentVariable("KOLEKTYV_PLUGIN_KEY_PASSWORD")
    }
    publishing {
        token = providers.environmentVariable("JETBRAINS_MARKETPLACE_TOKEN")
    }
}

// Unit tests assert the Ukrainian texts: without the IDE application the plugin uses the system language (I18n).
tasks.test {
    systemProperty("user.language", "uk")
    systemProperty("user.country", "UA")
}
