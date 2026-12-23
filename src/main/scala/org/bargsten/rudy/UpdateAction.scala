package org.bargsten.rudy

enum UpdateMode {
  case Safe, Force, Keep
}

enum UpdateAction {
  case Nothing, Overwrite, KeepLocal, KeepDeleted, Conflict
}

object UpdateAction {
  def decide(base: String, local: Option[String], upstream: String, mode: UpdateMode): UpdateAction = (mode, local) match {
    case (UpdateMode.Force, Some(`upstream`)) if upstream == base => Nothing
    case (UpdateMode.Force, _)                                    => Overwrite
    case (_, None)                                                => KeepDeleted
    case (_, Some(`base`)) if upstream == base                    => Nothing
    case (UpdateMode.Keep, _)                                     => KeepLocal
    case (_, Some(`base` | `upstream`))                           => Overwrite
    case _ if upstream == base                                    => KeepLocal
    case _                                                        => Conflict
  }
}
