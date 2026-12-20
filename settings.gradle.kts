import org.apache.tools.ant.DirectoryScanner

pluginManagement { repositories { mavenCentral(); gradlePluginPortal() } }
// Include the project's ignore and line-ending rules in the SDK source distribution.
DirectoryScanner.removeDefaultExclude("**/.gitignore")
DirectoryScanner.removeDefaultExclude("**/.gitattributes")
dependencyResolutionManagement { repositories { mavenCentral() } }
rootProject.name = "oai-framework"
include("openai-client", "openai-agents", "examples")
