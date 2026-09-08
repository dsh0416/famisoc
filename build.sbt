// Full compiler version is synchronized from mise.lock by tools:update.
ThisBuild / scalaVersion := {
  val versions = new java.util.Properties
  IO.load(versions, file("project/build.properties"))
  versions.getProperty("scala.version")
}
ThisBuild / version := "0.1.0-SNAPSHOT"
ThisBuild / organization := "io.github.dsh0416"

val chiselVersion = "[7,8)"
lazy val verifyLock = taskKey[Unit]("Require a current dependency lock before verification")
lazy val Sim = config("sim") extend Test

lazy val root = (project in file("."))
  .configs(Sim)
  .settings(inConfig(Sim)(Defaults.testSettings))
  .settings(
    name := "famisoc",
    Sim / dependencyClasspath := (Test / fullClasspath).value,
    Sim / parallelExecution := false,
    Sim / logBuffered := false,
    // Native window APIs run on the child JVM's main thread, not an sbt task thread.
    Sim / run / fork := true,
    // sbt-lock defaults to Compile only; lock tests and compiler plugins too.
    com.github.tkawachi.sbtlock.SbtLockKeys.collectLockModuleIDs :=
      update.value.configurations.flatMap(_.modules).filterNot(_.evicted).map(_.module).distinct,
    Compile / dependencyOverrides := Seq.empty,
    dependencyOverrides := (Compile / dependencyOverrides).value,
    verifyLock := {
      require(file("lock.sbt").isFile && sbtLockHashIsUpToDate.value,
        "Dependency lock missing or stale; run mise run deps:update")
    },
    libraryDependencies ++= Seq(
      "org.chipsalliance" %% "chisel" % chiselVersion,
      "org.scalatest" %% "scalatest" % "[3,4)" % Test
    ) ++ Seq("lwjgl", "lwjgl-openal", "lwjgl-glfw", "lwjgl-opengl").flatMap { module =>
      // Host-only dependencies. Keep both supported hosts in the portable lock.
      Seq("org.lwjgl" % module % "3.4.0" % Test) ++
        Seq("natives-windows", "natives-linux").map { platform =>
          "org.lwjgl" % module % "3.4.0" % Test classifier platform
        }
    },
    addCompilerPlugin(
      "org.chipsalliance" % "chisel-plugin" % chiselVersion cross CrossVersion.full
    ),
    scalacOptions ++= Seq(
      "-deprecation",
      "-feature",
      "-unchecked",
      "-language:reflectiveCalls",
      "-Xcheckinit",
      "-Ymacro-annotations"
    )
  )
