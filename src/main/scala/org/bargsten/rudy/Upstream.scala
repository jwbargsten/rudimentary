package org.bargsten.rudy

import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

import sttp.client4.*
import sttp.model.{StatusCode, Uri}

import error.{NotFoundError, UpstreamError}

/** One immutable version of a source. File paths are relative to the source's root. */
final case class Snapshot(resolved: String, url: String, files: List[RemoteFile])

final class Upstream(backend: SyncBackend, githubToken: Option[String]) {
  def resolveRef(repo: Source.GitHub, ref: String): String = {
    val body = get(uri"https://api.github.com/repos/${repo.owner}/${repo.repo}/commits/$ref", githubToken) match {
      case (StatusCode.Ok, body) => body
      case (StatusCode.NotFound | StatusCode.UnprocessableEntity, _) =>
        throw NotFoundError(s"$repo: no ref '$ref', or no access to the repository (GITHUB_TOKEN is used if set)")
      case (StatusCode.Forbidden | StatusCode.TooManyRequests, _) =>
        throw UpstreamError(s"$repo: GitHub refused the request, probably its rate limit (GITHUB_TOKEN raises it)")
      case (status, _) => throw UpstreamError(s"$repo: GitHub answered $status")
    }
    ujson.read(body)("sha").str
  }

  /** For a URL there is no way to ask for a version: callers compare the hash with what they expect. */
  def download(source: Source, resolved: String): Snapshot = source match {
    case repo: Source.GitHub => downloadRepo(repo, resolved)
    case Source.Url(url)     => downloadUrl(url)
  }

  def downloadRepo(repo: Source.GitHub, sha: String): Snapshot = {
    val url     = uri"https://codeload.github.com/${repo.owner}/${repo.repo}/tar.gz/$sha"
    val archive = GZIPInputStream(ByteArrayInputStream(requireOk(url, githubToken))).readAllBytes()
    // GitHub puts everything below one directory named after the repository and the commit.
    val files = Tar.extract(archive).map(f => f.copy(path = f.path.dropWhile(_ != '/').drop(1)))
    Snapshot(sha, url.toString, files)
  }

  def downloadUrl(url: String): Snapshot = {
    val target = Uri.parse(url).fold(message => throw NotFoundError(s"$url: $message"), identity)
    val name   = target.path.lastOption.filter(_.nonEmpty).getOrElse("index")
    val file   = RemoteFile(name, requireOk(target, None), executable = false)
    Snapshot(file.hash, url, List(file))
  }

  private def requireOk(url: Uri, token: Option[String]): Array[Byte] = get(url, token) match {
    case (StatusCode.Ok, body)       => body
    case (StatusCode.NotFound, _)    => throw NotFoundError(s"$url: not found")
    case (status, _)                 => throw UpstreamError(s"$url: the server answered $status")
  }

  private def get(url: Uri, token: Option[String]): (StatusCode, Array[Byte]) = {
    val request = basicRequest.header("User-Agent", "rudy").get(url).response(asByteArrayAlways)
    try {
      val response = token.fold(request)(request.auth.bearer(_)).send(backend)
      (response.code, response.body)
    } catch {
      case e: SttpClientException => throw UpstreamError(s"$url: ${Option(e.getCause).getOrElse(e).getMessage}")
    }
  }
}
