rootProject.name = "IDEAPlugins"

include(":koin-dependency-navigation")
include(":navigation-flow-diagram:analyzer", ":navigation-flow-diagram:cli", ":navigation-flow-diagram:idea-plugin")
include(":navigation-flow-diagram:openidea-plugin")
include(":function-call-graph")
include(":openidea:analyzer", ":openidea:bootstrap")
include(":koin-dependency-navigation:openidea-plugin", ":function-call-graph:openidea-plugin")
