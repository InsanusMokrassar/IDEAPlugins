plugins { base }

version = project(":function-call-graph").version
extra["analyzerProject"] = ":openidea:analyzer"
extra["rustArtifact"] = "function_call_graph_openidea"
apply(from = rootProject.file("openidea/plugin.gradle"))
