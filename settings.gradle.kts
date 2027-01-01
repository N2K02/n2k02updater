pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
// Environment variables provided by Actions may exist but be empty when a secret
// is absent. Provider.orElse alone does not treat an empty string as absent.
fun nonBlankCredential(preferred: String?, fallback: String?): String? =
    preferred?.takeIf { it.isNotBlank() } ?: fallback?.takeIf { it.isNotBlank() }

// Configuration-time regression checks use synthetic values only. Never print credentials.
check(nonBlankCredential("", "fallback") == "fallback")
check(nonBlankCredential("  ", "fallback") == "fallback")
check(nonBlankCredential(null, "fallback") == "fallback")
check(nonBlankCredential("preferred", "fallback") == "preferred")
check(nonBlankCredential("", "") == null)

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // The smoke app consumes the actual staged updater artifact; it is CI-only.
        exclusiveContent {
            forRepository { mavenLocal() }
            filter { includeModule("dev.n2k02", "updater") }
        }
        // Only the synthetic consumer uses this exact published shared theme.
        exclusiveContent {
            forRepository {
                maven {
                    url = uri("https://maven.pkg.github.com/N2K02/n2k02theme")
                    credentials {
                        username = nonBlankCredential(providers.environmentVariable("GITHUB_ACTOR").orNull, "N2K02")
                        password = nonBlankCredential(
                            providers.environmentVariable("N2K02_PACKAGES_TOKEN").orNull,
                            providers.environmentVariable("GITHUB_TOKEN").orNull,
                        )
                    }
                }
            }
            filter { includeModule("dev.n2k02", "theme") }
        }
        exclusiveContent {
            forRepository {
                maven {
                    url = uri("https://maven.pkg.github.com/N2K02/n2k02NetworkCore")
                    credentials {
                        username = nonBlankCredential(providers.environmentVariable("GITHUB_ACTOR").orNull, "N2K02")
                        password = nonBlankCredential(
                            providers.environmentVariable("N2K02_PACKAGES_TOKEN").orNull,
                            providers.environmentVariable("GITHUB_TOKEN").orNull,
                        )
                    }
                }
            }
            filter {
                includeModule("dev.n2k02", "networkcore")
                includeModule("dev.n2k02", "networkcore-updater")
            }
        }
    }
}
rootProject.name = "n2k02updater"
include(":updater")
if (providers.gradleProperty("arneSmoke").orNull == "true") include(":smoke")
