plugins { base }

version = project(":koin-dependency-navigation").version
extra["analyzerProject"] = ":openidea:analyzer"
extra["rustArtifact"] = "koin_dependency_navigation_openidea"
apply(from = rootProject.file("openidea/plugin.gradle"))
