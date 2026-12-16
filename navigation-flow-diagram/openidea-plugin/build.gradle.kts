plugins { base }

extra["analyzerProject"] = ":navigation-flow-diagram:cli"
extra["rustArtifact"] = "navigation_flow_diagram_openidea"
apply(from = rootProject.file("openidea/plugin.gradle"))
