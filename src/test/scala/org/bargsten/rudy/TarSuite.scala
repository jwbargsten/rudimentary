package org.bargsten.rudy

import error.UpstreamError

class TarSuite extends munit.FunSuite {
  test("a pax record without length does not hang") {
    val header = new Array[Byte](512)
    header(0) = 'x'
    "00000000010".getBytes.copyToArray(header, 124)
    header(156) = 'x'
    val content = "0 path=a".getBytes.padTo(512, 0.toByte)
    intercept[UpstreamError](Tar.extract(header ++ content))
  }
}
