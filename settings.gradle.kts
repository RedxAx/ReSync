rootProject.name = "ReSync"
apply(from = file("../Rebase/gradle/restudio-workspace.settings.gradle"))
if (extra["reStudioSourceDependencies"] as Boolean) {
    includeBuild("../ReScreen") {
        dependencySubstitution {
            substitute(module("dev.restudio:rescreen-core")).using(project(":core"))
        }
    }
}
include("ReSyncCore")
include("ReSyncVelocity")
