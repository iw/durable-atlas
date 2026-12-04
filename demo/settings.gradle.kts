// On a machine that cannot reach Maven Central or the Gradle Plugin Portal, the Gradle property
// `durable-atlas.repositories` names the repositories to use in their place, separated by commas, as
// for the tool's own build. Plugins and libraries are then looked for in each of them, in the order given.

pluginManagement {
    repositories {
        val mirrors = providers.gradleProperty("durable-atlas.repositories").orNull
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        mirrors.forEach { url ->
            maven(url) { isAllowInsecureProtocol = url.startsWith("http:", ignoreCase = true) }
        }
        if (mirrors.isEmpty()) {
            gradlePluginPortal()
            mavenCentral()
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        val mirrors = providers.gradleProperty("durable-atlas.repositories").orNull
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        mirrors.forEach { url ->
            maven(url) { isAllowInsecureProtocol = url.startsWith("http:", ignoreCase = true) }
        }
        if (mirrors.isEmpty()) {
            mavenCentral()
        }
    }
}

rootProject.name = "orders-demo"

include(
    ":loyalty",
    ":orders",
)
