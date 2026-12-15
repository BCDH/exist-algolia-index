val jaxbApiV = "3.0.1"

val jaxbImplV = "3.0.2"

ThisBuild / versionScheme := Some("semver-spec")

// Keep the schema compiler out of the plugin's runtime and assembly classpaths.
lazy val Xjc = config("xjc").hide

lazy val root = Project("exist-algolia-index", file("."))
  .configs(Xjc)
  .settings(
    name := "exist-algolia-index",
    organization := "org.humanistika.exist.index.algolia",
    scalaVersion := "2.13.17",
    licenses := Seq("GNU General Public License, version 3" -> url("http://opensource.org/licenses/gpl-3.0")),
    homepage := Some(url("https://github.com/bcdh/exist-algolia-index")),
    startYear := Some(2016),
    description := "An eXist-db Index Plugin for Indexing with Algolia",
    organizationName := "Belgrade Center for Digital Humanities",
    organizationHomepage := Some(url("http://bcdh.org")),
    javacOptions ++= Seq("--release", "8"),
    scmInfo := Some(ScmInfo(
      url("https://github.com/bcdh/exist-algolia-index"),
      "scm:git@github.com:bcdh/exist-algolia-index.git")
    ),
    developers := List(
      Developer(
        id = "adamretter",
        name = "Adam Retter",
        email = "adam@evolvedbinary.com",
        url = url("https://www.evolvedbinary.com")
      ),
      Developer(
        id = "mamroure",
        name = "Younes Bahloul",
        email = "younes@evolvedbinary.com",
        url = url("https://www.evolvedbinary.com")
      )
    ),
    // A separate line comment keeps headerCreate from replacing historical copyright blocks.
    headerLicense := Some(HeaderLicense.Custom("This file is part of exist-algolia-index. See LICENSE for the GNU GPL version 3 text.")),
    headerMappings := Map(
      HeaderFileType.scala -> HeaderCommentStyle.cppStyleLineComment,
      HeaderFileType.java  -> HeaderCommentStyle.cppStyleLineComment
    ),
    Test / headerSources := {
      val helper = (Test / scalaSource).value / "org/humanistika/exist/index/algolia/ExistSpecHelper.scala"
      // This file carries Adam Retter's own BSD notice. Never insert a GPL header into it.
      val sources = (Test / headerSources).value
      if (sources.contains(helper)) {
        val notice = IO.read(helper).replace("\r\n", "\n").split("package org\\.", 2).head
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(notice.getBytes("UTF-8"))
        require(digest.map(b => f"$b%02x").mkString == "782e916cc0de3389f6770bad064395f43c5c7655b3a47ac493f58106975ae4df",
          "Review changes to the original BSD notice in ExistSpecHelper.scala")
      }
      sources.filterNot(_ == helper)
    },
    libraryDependencies ++= Seq(
      "org.glassfish.jaxb" % "jaxb-xjc" % jaxbImplV % Xjc,
      "org.glassfish.jaxb" % "jaxb-runtime" % jaxbImplV % Xjc
    ),
    Compile / sourceGenerators += Def.task {
      import scala.sys.process.Process

      val schema = (Compile / resourceDirectory).value / "xsd" / "exist-algolia-index-config.xsd"
      val output = (Compile / sourceManaged).value / "xjc"
      val jars = update.value.select(configurationFilter(Xjc.name))
      val javaExe = file(sys.props("java.home")) / "bin" / "java"
      val log = streams.value.log
      val generate = FileFunction.cached(streams.value.cacheDirectory / "xjc", FilesInfo.hash, FilesInfo.hash) { _: Set[File] =>
        log.info("Generating JAXB bindings from " + schema.getName)
        IO.delete(output)
        IO.createDirectory(output)
        val command = Seq(javaExe.getAbsolutePath, "-cp", jars.mkString(java.io.File.pathSeparator),
          "com.sun.tools.xjc.XJCFacade", "-no-header", "-d", output.getAbsolutePath, schema.getAbsolutePath)
        if (Process(command).! != 0) sys.error("XJC failed for " + schema)
        val sources = (output ** "*.java").get.toSet
        if (sources.isEmpty) sys.error("XJC generated no Java sources")
        sources
      }
      generate(jars.toSet + schema).toSeq.sortBy(_.getPath)
    }.taskValue,
    libraryDependencies ++= {

  val catsCoreV = "2.13.0"
  val existV = "6.4.1"
  val algoliaV = "2.19.0"
  val akkaV = "2.6.20"
  val jacksonV = "2.13.4"

  Seq(
        "org.scala-lang.modules" %% "scala-java8-compat" % "1.0.2",
        "org.typelevel" %% "cats-core" % catsCoreV,

        "org.parboiled" %% "parboiled" % "2.5.1",

        "jakarta.xml.bind" % "jakarta.xml.bind-api" % jaxbApiV % Provided,
        "org.glassfish.jaxb" % "jaxb-runtime" % jaxbImplV % Provided,

        "org.clapper" %% "grizzled-slf4j" % "1.3.4"
          exclude("org.slf4j", "slf4j-api"),

        "org.exist-db" % "exist-core" % existV % Provided,
        "net.sf.saxon" % "Saxon-HE" % "9.9.1-8" % Provided,
        "com.fasterxml.jackson.core" % "jackson-core" % jacksonV % Provided,
        "commons-codec" % "commons-codec" % "1.23.0" % Provided,

        "com.fasterxml.jackson.core" % "jackson-databind" % jacksonV
          exclude("com.fasterxml.jackson.core", "jackson-core"),
        "com.algolia" % "algoliasearch" % algoliaV
          exclude("org.apache.httpcomponents", "*"),
        "com.algolia" % "algoliasearch-common" % algoliaV
          exclude("com.fasterxml.jackson.core", "jackson-core")
          exclude("com.fasterxml.jackson.core", "jackson-databind")
          exclude("org.apache.commons", "commons-lang3")
          exclude("org.slf4j", "slf4j-api"),

        "com.typesafe.akka" %% "akka-actor" % akkaV,
        "com.typesafe.akka" %% "akka-testkit" % akkaV,

        "org.specs2" %% "specs2-core" % "4.23.0" % Test,
        "org.easymock" % "easymock" % "5.7.0" % Test,

        "org.exist-db" % "exist-start" % existV % Test,
        "org.apache.httpcomponents" % "httpclient" % "4.5.14" % Test
      )
    },
//    scalacOptions in Test ++= Seq("-Yrangepos")
    resolvers += Resolver.mavenLocal
  )

// Fancy up the Assembly JAR
Compile / packageBin / packageOptions += {
  import java.text.SimpleDateFormat
  import java.util.Calendar
  import java.util.jar.Manifest
  import scala.sys.process._

  val gitCommit = "git rev-parse HEAD".!!.trim
  val gitTag = s"git name-rev --tags --name-only $gitCommit".!!.trim

  val additional = Map(
    "Build-Timestamp" -> new SimpleDateFormat("yyyyMMddHHmmss").format(Calendar.getInstance.getTime),
    "Built-By" -> sys.props("user.name"),
    "Build-Tag" -> gitTag,
    "Source-Repository" -> "scm:git:https://github.com/bcdh/exist-algolia-index.git",
    "Git-Commit-Abbrev" -> gitCommit.substring(0, 7),
    "Git-Commit" -> gitCommit,
    "Build-Jdk" -> sys.props("java.runtime.version"),
    "Description" -> "An eXist-db Index Plugin for Indexing with Algolia",
    "Build-Version" -> "N/A",
    "License" -> "GNU General Public License, version 3"
  )

  val manifest = new Manifest
  val attributes = manifest.getMainAttributes
  for((k, v) <- additional)
    attributes.putValue(k, v)
  Package.JarManifest(manifest)
}

Compile / assembly / artifact := {
  val art = (Compile / assembly / artifact).value
  art.withClassifier(Some("assembly"))
}

assembly / assemblyMergeStrategy := {
  case PathList("META-INF", "versions", "9", xs @ _*) => MergeStrategy.discard
  case x if x.endsWith("module-info.class") => MergeStrategy.discard
  case x =>
    val oldStrategy = (assembly / assemblyMergeStrategy).value
    oldStrategy(x)
}

addArtifact(Compile / assembly / artifact, assembly)

pomExtra := (
  <developers>
    <developer>
      <id>adamretter</id>
      <name>Adam Retter</name>
      <url>http://www.adamretter.org.uk</url>
    </developer>
  </developers>
  <scm>
    <url>git@github.com:bcdh/exist-algolia-index.git</url>
    <connection>scm:git:git@github.com:bcdh/exist-algolia-index.git</connection>
  </scm>)
