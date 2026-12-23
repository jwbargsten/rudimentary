package org.bargsten.rudy

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors

import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}

import error.{ForbiddenError, NotFoundError, UpstreamError}

final case class Report(path: os.SubPath, outcome: String)

final case class FileStatus(file: LockedFile, state: FileState, base: Option[os.Path], incoming: Option[os.Path])

final case class ProjectStatus(files: List[FileStatus], notInstalled: List[Dependency])

object Project {
  val ManifestName = "rudy.toml"
  val LockfileName = "rudy.lock"
  val CacheDir     = ".rudy"

  private val ParallelDownloads = 8
}

/** The commands. Everything is fetched and checked before the first file is written. */
final class Project(root: os.Path, upstream: Upstream) {
  import Project.*

  private val manifestPath = root / ManifestName
  private val lockfilePath = root / LockfileName
  private val cache        = root / CacheDir

  def add(source: Source, ref: Option[String], path: Option[os.SubPath], to: os.SubPath, force: Boolean): List[Report] = withLock {
    val dependency = Dependency.of(source, ref, path, to).toTry.get
    val text       = Manifest.append(readIfExists(manifestPath), dependency)
    Manifest.parse(text).toTry.get
    val locked    = loadLockfile()
    val snapshot  = fetchLatest(dependency)
    val now       = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    val files     = selectFiles(dependency, snapshot)
    if (!force) verifyCanCreate(files)
    val installed = files.map((dest, remote) => writeUpstream(lockFile(dependency, dest, remote, snapshot, now), remote))
    saveLockfile(locked.filterNot(f => dependency.installs(f.path)) ++ installed)
    os.write.over(manifestPath, text)
    installed.map(f => Report(f.path, "added"))
  }

  /** Restores missing files at their locked version. Never looks at refs and never touches a file that exists. */
  def install(): List[Report] = withLock {
    val locked = loadLockfile()
    verifyLockfileCurrent(loadManifest(), locked)
    val (missing, present) = locked.partition(f => !os.exists(root / f.path))
    restoreCache(missing ++ present.filter(_.incoming.nonEmpty))
    missing.foreach(f => os.copy.over(cache / "base" / f.path, root / f.path, createFolders = true))
    saveLockfile(present ++ missing.map(f => f.copy(localHash = f.baseHash)))
    missing.map(f => Report(f.path, "restored")) ++ present.map(f => Report(f.path, findState(f).label))
  }

  def update(paths: List[os.SubPath], mode: UpdateMode): List[Report] = withLock {
    val dependencies = loadManifest()
    val locked       = loadLockfile()
    val known        = dependencies.map(_.to) ++ locked.map(_.path)
    paths.find(p => !known.exists(_.startsWith(p))).foreach(p => throw NotFoundError(s"'$p' is not tracked"))

    def selected(path: os.SubPath): Boolean = paths.isEmpty || paths.exists(path.startsWith)
    val chosen = dependencies.filter(d => paths.isEmpty || paths.exists(p => p.startsWith(d.to) || d.to.startsWith(p)))
    val now    = Instant.now().truncatedTo(ChronoUnit.SECONDS)

    val byPath    = locked.map(f => f.path -> f).toMap
    val snapshots = fetchInParallel(chosen)(d => fetchIfChanged(d, locked.filter(f => d.installs(f.path)), mode))
    val steps = for {
      dependency     <- chosen
      snapshot       <- snapshots(dependency).toList
      (dest, remote) <- selectFiles(dependency, snapshot)
      if selected(dest)
    } yield (lockFile(dependency, dest, remote, snapshot, now), remote)

    val created = steps.filter((f, _) => !byPath.contains(f.path))
    if (mode != UpdateMode.Force) verifyCanCreate(created.map((f, remote) => (f.path, remote)))

    val updated = steps.map { (latest, remote) =>
      byPath.get(latest.path) match {
        case None          => (writeUpstream(latest, remote), Report(latest.path, "added"))
        case Some(current) => updateFile(current, latest, remote, mode)
      }
    }
    val touched   = steps.map((f, _) => f.path).toSet
    val untouched = locked.filterNot(f => touched(f.path))
    // Without a snapshot the dependency is up to date. With one, a file missing from it was deleted upstream.
    val (kept, orphaned) = untouched.partition(f => !selected(f.path) || dependencies.exists(_.installs(f.path)))
    orphaned.foreach(clearCache)
    saveLockfile(kept ++ updated.map(_._1))

    updated.map(_._2) ++ orphaned.map(f => Report(f.path, "no longer in rudy.toml, file kept")) ++
      kept.filter(f => selected(f.path)).map { f =>
        val gone = chosen.exists(d => d.installs(f.path) && snapshots(d).nonEmpty)
        Report(f.path, if (gone) "deleted upstream, file kept" else findState(f).label)
      }
  }

  private def updateFile(current: LockedFile, latest: LockedFile, remote: RemoteFile, mode: UpdateMode): (LockedFile, Report) = {
    val local = hashLocal(current.path)
    val (file, outcome) = UpdateAction.decide(current.baseHash, local, latest.baseHash, mode) match {
      case UpdateAction.Overwrite   => (writeUpstream(latest, remote), "updated")
      case UpdateAction.Nothing     => (settle(latest), "clean")
      case UpdateAction.KeepDeleted => (current, "deleted, not restored")
      case UpdateAction.KeepLocal if latest.baseHash == current.baseHash =>
        (settle(latest.copy(localHash = local.getOrElse(current.localHash))), "modified, no upstream change")
      case UpdateAction.KeepLocal => (current, "kept, upstream changed")
      case UpdateAction.Conflict =>
        writeFile(cache / "incoming" / current.path, remote)
        val incoming = Incoming(latest.resolved, latest.url, latest.fetchedAt, latest.baseHash)
        (current.copy(localHash = local.getOrElse(current.localHash), incoming = Some(incoming)), "conflict")
    }
    (file.copy(requested = latest.requested), Report(current.path, outcome))
  }

  def readStatus(): ProjectStatus = {
    val locked = loadLockfile()
    val files = locked.map { f =>
      FileStatus(
        f,
        findState(f),
        Some(cache / "base" / f.path).filter(os.exists),
        Some(cache / "incoming" / f.path).filter(p => f.incoming.nonEmpty && os.exists(p))
      )
    }
    ProjectStatus(files, loadManifest().filterNot(d => locked.exists(f => d.installs(f.path))))
  }

  /** Unified diffs base→local and, for a conflict, base→incoming. */
  def diff(path: os.SubPath): String = withLock {
    val file = requireLocked(path)
    restoreCache(List(file))
    val base  = cache / "base" / path
    val local = if (os.exists(root / path)) (root / path).toString else "/dev/null"
    val diffs = runDiff(base.toString, local, s"base/$path", s"local/$path") ::
      file.incoming.toList.map(_ => runDiff(base.toString, (cache / "incoming" / path).toString, s"base/$path", s"incoming/$path"))
    diffs.mkString
  }

  private def runDiff(from: String, to: String, fromLabel: String, toLabel: String): String = {
    val result = os.proc("diff", "-u", "-L", fromLabel, "-L", toLabel, from, to).call(check = false)
    if (result.exitCode > 1) throw NotFoundError(s"diff failed for $toLabel")
    result.out.text()
  }

  def resolve(path: os.SubPath): Report = withLock {
    val file     = requireLocked(path)
    val incoming = file.incoming.getOrElse(throw NotFoundError(s"'$path' has no conflict"))
    val local    = hashLocal(path).getOrElse(throw NotFoundError(s"'$path' does not exist"))
    restoreCache(List(file))
    os.move.over(cache / "incoming" / path, cache / "base" / path)
    val resolved = file.copy(
      resolved = incoming.resolved,
      url = incoming.url,
      fetchedAt = incoming.fetchedAt,
      baseHash = incoming.hash,
      localHash = local,
      incoming = None
    )
    saveLockfile(loadLockfile().filterNot(_.path == path) :+ resolved)
    Report(path, s"resolved, ${resolved.state.label}")
  }

  def remove(path: os.SubPath, force: Boolean): List[Report] = withLock {
    val files   = findTracked(path)
    val changed = files.filter(f => findState(f) == FileState.Modified || findState(f) == FileState.Conflict)
    if (changed.nonEmpty && !force)
      throw ForbiddenError(s"locally modified: ${changed.map(_.path).mkString(", ")} (use --force to delete, or eject)")
    untrack(path, files)
    files.foreach(f => os.remove(root / f.path, checkExists = false))
    files.map(f => Report(f.path, "removed"))
  }

  def eject(path: os.SubPath): List[Report] = withLock {
    val files = findTracked(path)
    untrack(path, files)
    files.map(f => Report(f.path, "no longer tracked, file kept"))
  }

  private def findTracked(path: os.SubPath): List[LockedFile] = {
    val dependency = loadManifest().find(_.installs(path)).getOrElse(throw NotFoundError(s"'$path' is not tracked"))
    if (dependency.to != path) throw ForbiddenError(s"'$path' was installed as part of '${dependency.to}', name that instead")
    loadLockfile().filter(f => dependency.installs(f.path))
  }

  private def untrack(path: os.SubPath, files: List[LockedFile]): Unit = {
    os.write.over(manifestPath, Manifest.remove(os.read(manifestPath), path))
    saveLockfile(loadLockfile().filterNot(files.contains))
    files.foreach(clearCache)
  }

  private def fetchLatest(dependency: Dependency): Snapshot = dependency.source match {
    case repo: Repository => upstream.downloadRepo(repo, upstream.resolveRef(repo, dependency.requested.get), dependency.requested, dependency.wants)
    case Source.Url(url)  => upstream.downloadUrl(url)
  }

  /** None when all files of the dependency are already locked at the latest commit. */
  private def fetchIfChanged(dependency: Dependency, locked: List[LockedFile], mode: UpdateMode): Option[Snapshot] =
    dependency.source match {
      case repo: Repository if mode != UpdateMode.Force =>
        val sha = upstream.resolveRef(repo, dependency.requested.get)
        val current = locked.nonEmpty && locked.forall { f =>
          val upstreamPath = dependency.path.getOrElse(os.sub) / f.path.relativeTo(dependency.to)
          f.source == repo && f.resolved == sha && f.requested == dependency.requested && f.incoming.isEmpty && f.upstream == upstreamPath
        }
        Option.when(!current)(upstream.downloadRepo(repo, sha, dependency.requested, dependency.wants))
      case _ => Some(fetchLatest(dependency))
    }

  private def fetchInParallel[K, V](keys: List[K])(fetch: K => V): Map[K, V] = {
    val pool = Executors.newFixedThreadPool(ParallelDownloads)
    try {
      given ExecutionContext = ExecutionContext.fromExecutor(pool)
      Await.result(Future.traverse(keys.distinct)(k => Future(k -> fetch(k))), Duration.Inf).toMap
    } finally pool.shutdown()
  }

  private def selectFiles(dependency: Dependency, snapshot: Snapshot): List[(os.SubPath, RemoteFile)] = {
    val path = dependency.path.fold("")(_.toString)
    val files = snapshot.files
    if (files.isEmpty) throw NotFoundError(s"${dependency.source}: no file or directory '$path' at ${snapshot.resolved}")
    dependency.source match {
      case _: Source.Url => files.map((dependency.to, _))
      case _: Repository =>
        files.map { f =>
          val inside = f.path.stripPrefix(path).stripPrefix("/")
          val dest   = if (inside.isEmpty) dependency.to.toString else s"${dependency.to}/$inside"
          (ProjectPath.parseDestination(dest).toTry.get, f)
        }
    }
  }

  private def verifyCanCreate(files: List[(os.SubPath, RemoteFile)]): Unit = {
    val existing = files.collect { case (dest, remote) if hashLocal(dest).exists(_ != remote.hash) => dest }
    if (existing.nonEmpty) throw ForbiddenError(s"already exists with other content: ${existing.mkString(", ")} (--force overwrites)")
  }

  private def verifyLockfileCurrent(dependencies: List[Dependency], locked: List[LockedFile]): Unit = {
    val stale = dependencies.filter { d =>
      val files = locked.filter(f => d.installs(f.path))
      files.isEmpty || files.exists(f => f.source != d.source || f.requested != d.requested)
    }
    if (stale.nonEmpty)
      throw ForbiddenError(s"$LockfileName does not match $ManifestName for ${stale.map(_.to).mkString(", ")}: run 'rudy update'")
  }

  private def lockFile(dependency: Dependency, dest: os.SubPath, remote: RemoteFile, snapshot: Snapshot, now: Instant): LockedFile =
    LockedFile(
      path = dest,
      source = dependency.source,
      requested = dependency.requested,
      resolved = snapshot.resolved,
      upstream = ProjectPath.parse(remote.path).toTry.get,
      url = snapshot.url,
      fetchedAt = now,
      baseHash = remote.hash,
      localHash = remote.hash,
      incoming = None
    )

  private def writeUpstream(file: LockedFile, remote: RemoteFile): LockedFile = {
    writeFile(root / file.path, remote)
    writeFile(cache / "base" / file.path, remote)
    settle(file)
  }

  /** Drops an incoming version that is no longer in conflict. */
  private def settle(file: LockedFile): LockedFile = {
    os.remove(cache / "incoming" / file.path, checkExists = false)
    file
  }

  private def writeFile(path: os.Path, remote: RemoteFile): Unit = {
    os.write.over(path, remote.content, createFolders = true)
    if (remote.executable) path.toIO.setExecutable(true, false)
  }

  /** Downloads the base and incoming versions that are missing from the cache, at their locked version. */
  private def restoreCache(files: List[LockedFile]): Unit = {
    val wanted = files.flatMap { f =>
      (cache / "base" / f.path, f, f.resolved, f.baseHash) ::
        f.incoming.toList.map(i => (cache / "incoming" / f.path, f, i.resolved, i.hash))
    }
    val missing = wanted.filterNot((path, _, _, hash) => hashFile(path).contains(hash))
    val needed  = missing.groupMap((_, f, resolved, _) => (f.source, resolved))((_, f, _, _) => f.upstream.toString)
    val snapshots = fetchInParallel(needed.keys.toList) { (source, resolved) =>
      upstream.download(source, resolved, needed((source, resolved)).toSet)
    }
    val found = missing.map { (path, f, resolved, hash) =>
      val remote = snapshots((f.source, resolved)).files
        .find(r => r.hash == hash && ProjectPath.parse(r.path).contains(f.upstream))
        .getOrElse(throw UpstreamError(s"${f.path}: ${f.source} no longer serves the locked content: run 'rudy update'"))
      (path, remote)
    }
    found.foreach(writeFile)
  }

  private def clearCache(file: LockedFile): Unit =
    List("base", "incoming").foreach(kind => os.remove(cache / kind / file.path, checkExists = false))

  private def withLock[A](run: => A): A = {
    os.write.over(cache / ".gitignore", "*\n", createFolders = true)
    ProjectLock.withLock(cache / "lock")(run)
  }

  private def findState(file: LockedFile): FileState = FileState.of(file, hashLocal(file.path))

  private def hashLocal(path: os.SubPath): Option[String] = hashFile(root / path)

  private def hashFile(path: os.Path): Option[String] =
    Option.when(os.exists(path))(s"sha256:${Sha256.toHex(os.read.bytes(path))}")

  private def requireLocked(path: os.SubPath): LockedFile =
    loadLockfile().find(_.path == path).getOrElse(throw NotFoundError(s"'$path' is not tracked"))

  private def loadManifest(): List[Dependency] = Manifest.parse(readIfExists(manifestPath)).toTry.get

  private def loadLockfile(): List[LockedFile] = Lockfile.parse(readIfExists(lockfilePath)).toTry.get

  private def readIfExists(path: os.Path): String = if (os.exists(path)) os.read(path) else ""

  private def saveLockfile(files: List[LockedFile]): Unit = {
    val temp = cache / LockfileName
    os.write.over(temp, Lockfile.render(files))
    os.move.over(temp, lockfilePath)
  }
}
