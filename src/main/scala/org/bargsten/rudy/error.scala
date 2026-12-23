package org.bargsten.rudy

import scala.util.control.NoStackTrace

object error {
  sealed trait DomainError extends Exception {
    def msg: String

    override def getMessage: String = msg
  }

  final case class DecodeError(msg: String) extends DomainError, NoStackTrace

  final case class NotFoundError(msg: String) extends DomainError, NoStackTrace

  final case class ForbiddenError(msg: String) extends DomainError, NoStackTrace

  final case class UpstreamError(msg: String) extends DomainError, NoStackTrace
}
