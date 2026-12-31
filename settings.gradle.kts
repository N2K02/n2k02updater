pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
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
        exclusiveContent {
            forRepository {
                maven {
                    url = uri("https://maven.pkg.github.com/N2K02/n2k02NetworkCore")
                    credentials {
                        username = providers.environmentVariable("GITHUB_ACTOR").orElse("N2K02").get()
                        password = providers.environmentVariable("N2K02_PACKAGES_TOKEN")
                            .orElse(providers.environmentVariable("GITHUB_TOKEN")).orNull
                    }
                }
            }
            filter { includeModule("dev.n2k02", "networkcore") }
        }
    }
}
rootProject.name = "n2k02updater"
include(":updater")
if (providers.gradleProperty("arneSmoke").orNull == "true") include(":smoke")
