package org.bargsten.rudy

import error.DecodeError

/** `Safe` leaves conflicts to the setting `on_conflict`, and overwrites only what git has. `Overwrite` gives up local changes in any
  * conflict, `Reset` always, and `Keep` never writes over a file.
  */
enum UpdateMode {
  case Safe, Overwrite, Reset, Keep
}

/** The setting `on_conflict` in rudy.toml, for all dependencies or for one. */
enum OnConflict {
  case Keep, Overwrite
}

object OnConflict {
  def parse(v: String): Either[DecodeError, OnConflict] = v match {
    case "keep"      => Right(Keep)
    case "overwrite" => Right(Overwrite)
    case _           => Left(DecodeError(s"invalid on_conflict '$v': expected \"keep\" or \"overwrite\""))
  }
}

enum UpdateAction {
  case Nothing, Overwrite, KeepLocal, KeepDeleted, Conflict, OverwriteConflict
}

object UpdateAction {
  def decide(base: String, local: Option[String], upstream: String, mode: UpdateMode): UpdateAction = (mode, local) match {
    case (UpdateMode.Reset, Some(`upstream`)) if upstream == base => Nothing
    case (UpdateMode.Reset, _)                                    => Overwrite
    case (_, None)                                                => KeepDeleted
    case (_, Some(`base`)) if upstream == base                    => Nothing
    case (UpdateMode.Keep, _)                                     => KeepLocal
    case (_, Some(`base` | `upstream`))                           => Overwrite
    case _ if upstream == base                                    => KeepLocal
    case (UpdateMode.Overwrite, _)                                => OverwriteConflict
    case _                                                        => Conflict
  }
}
