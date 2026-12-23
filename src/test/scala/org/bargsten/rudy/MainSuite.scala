package org.bargsten.rudy

class MainSuite extends munit.FunSuite {
  test("options may follow paths") {
    assertEquals(
      Main.moveOptionsFirst(List("add", "github:a/b", "README", "--to", "docs/", "--force")),
      List("add", "--to", "docs/", "--force", "github:a/b", "README")
    )
  }
}
