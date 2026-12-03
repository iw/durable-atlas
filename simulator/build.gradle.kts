plugins {
    id("durable-atlas.kotlin-jvm")
    application
}

// The simulator runs the workflows of a repository on the SDK's in-memory Temporal service. It is
// started on the repository's own runtime classpath, where the repository's Temporal SDK and Kotlin
// standard library take the place of the ones it was built with, so it depends on nothing that the
// SDK does not bring along: JSON is read and written with the SDK's own Jackson.
dependencies {
    implementation(libs.temporal.sdk)
    implementation(libs.temporal.testing)

    testRuntimeOnly(libs.slf4j.nop)
}

application {
    applicationName = "simulate"
    mainClass = "io.github.iw.durableatlas.simulator.MainKt"
}

// The jar is also the Java agent that, in an application's test mode, keeps its requests inside the simulation.
tasks.jar {
    manifest {
        attributes(
            "Premain-Class" to "io.github.iw.durableatlas.simulator.agent.Premain",
            "Agent-Class" to "io.github.iw.durableatlas.simulator.agent.Premain",
            "Can-Retransform-Classes" to "true",
        )
    }
}

// The init script that adds the `simulate` task to a build, beside the installation's lib directory.
distributions {
    main {
        contents {
            from("src/main/resources/io/github/iw/durableatlas/simulator") {
                include("simulate.init.gradle")
            }
        }
    }
}
