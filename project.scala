//> using scala 3.10.1
//> using platform native
//> using nativeVersion 0.5.14
//> using buildInfo
//> using options -feature -deprecation -Wunused:all
//> using dep com.lihaoyi::os-lib::0.11.10
//> using dep com.monovore::decline::2.6.2
//> using dep com.lihaoyi::upickle::4.4.3
//> using dep com.softwaremill.sttp.client4::core::4.2.0
//> using dep com.indoorvivants::toml::0.3.0
// munit pulls in the Scala 2.13 builds of the native libraries, which clash with the Scala 3 ones.
//> using test.dep org.scalameta::munit::1.3.7,exclude=org.scala-native%nativelib_native0.5_2.13,exclude=org.scala-native%clib_native0.5_2.13,exclude=org.scala-native%posixlib_native0.5_2.13,exclude=org.scala-native%windowslib_native0.5_2.13,exclude=org.scala-native%javalib_native0.5_2.13,exclude=org.scala-native%auxlib_native0.5_2.13,exclude=org.scala-native%scalalib_native0.5_2.13
