package org.bargsten.rudy

import UpdateAction.*

class UpdateActionSuite extends munit.FunSuite {
  private val local = List("unchanged" -> Some("base"), "changed" -> Some("mine"), "equal to upstream" -> Some("new"), "deleted" -> None)

  private def verifyMode(mode: UpdateMode, unchangedUpstream: List[UpdateAction], changedUpstream: List[UpdateAction]): Unit =
    for {
      (upstream, expected) <- List("base" -> unchangedUpstream, "new" -> changedUpstream)
      ((name, hash), expected) <- local.zip(expected)
    } test(s"$mode: local $name, upstream $upstream") {
      assertEquals(UpdateAction.decide("base", hash, upstream, mode), expected)
    }

  verifyMode(UpdateMode.Safe, List(Nothing, KeepLocal, KeepLocal, KeepDeleted), List(Overwrite, Conflict, Overwrite, KeepDeleted))
  verifyMode(UpdateMode.Reset, List(Nothing, Overwrite, Overwrite, Overwrite), List(Overwrite, Overwrite, Overwrite, Overwrite))
  verifyMode(
    UpdateMode.Overwrite,
    List(Nothing, KeepLocal, KeepLocal, KeepDeleted),
    List(Overwrite, OverwriteConflict, Overwrite, KeepDeleted)
  )
  verifyMode(UpdateMode.Keep, List(Nothing, KeepLocal, KeepLocal, KeepDeleted), List(KeepLocal, KeepLocal, KeepLocal, KeepDeleted))
}
