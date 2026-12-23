package org.bargsten.rudy

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors

import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}

import error.{ForbiddenError, NotFoundError, UpstreamError}

/** What happened to a file of a dependency, or to the dependency as a whole. */
final case class Report(name: String, path: Option[os.SubPath], outcome: String)

object Report {
  def of(file: LockedFile, outcome: String): Report = Report(file.name, Some(file.path), outcome)
}

/** A file offered by upstream, with its present lock entry if it has one. */
final private case class Step(latest: LockedFile, remote: RemoteFile, current: Option[LockedFile])

/** `gone` files were deleted upstream, `orphaned` ones are no longer in rudy.toml, `upToDate` ones needed no download. */
final private case class UpdatePlan(
    steps: List[Step],
    gone: List[LockedFile],
    orphaned: List[LockedFile],
    upToDate: List[LockedFile],
    unselected: List[LockedFile]
)

final case class FileStatus(file: LockedFile, state: FileState, base: Option[os.Path], incoming: Option[os.Path])

final case class ProjectStatus(files: List[FileStatus], notInstalled: List[Dependency])

object Project {
  val ManifestName = "rudy.toml"
  val LockfileName = "rudy.lock"
  val CacheDir = ".rudy"

  private val ParallelDownloads = 8
}

/** The commands. Everything is fetched and checked before the first file is written. */
final class Project(root: os.Path, upstream: Upstream) {
  import Project.*

  private val manifestPath = root / ManifestName
  private val lockfilePath = root / LockfileName
  private val cache = root / CacheDir

  /** Creates the dependency, or adds files to it if it exists with the same source and version. */
  def add(name: String, source: Source, version: Version, files: List[Mapping], force: Boolean): List[Report] = withLock {
    val text = readIfExists(manifestPath)
    val wanted = Dependency.of(name, source, version, files).toTry.get
    val (dependency, edited) = Manifest.parse(text).toTry.get.find(_.name == name) match {
      case None           => (wanted, Manifest.append(text, wanted).toTry.get)
      case Some(existing) => (extendDependency(existing, wanted), Manifest.addFiles(text, name, files).toTry.get)
    }
    val steps = planSteps(dependency, fetchLatest(dependency), loadLockfile(), readClock())
    if (!force) verifyCanCreate(steps)
    val installed = steps.map(s => writeUpstream(s.latest, s.remote))
    saveLockfile(loadLockfile().filterNot(f => installed.exists(_.path == f.path)) ++ installed)
    os.write.over(manifestPath, edited)
    installed.map(Report.of(_, "added"))
  }

  /** Without a version, the new files follow the one the dependency already has. */
  private def extendDependency(existing: Dependency, wanted: Dependency): Dependency = {
    val sameVersion = wanted.version == Version.Default || wanted.version == existing.version
    if (existing.source != wanted.source || !sameVersion)
      throw ForbiddenError(s"'${existing.name}' already exists with another source or version: ${existing.source}")
    if ((existing.files ++ wanted.files).exists(_.path == os.sub))
      throw ForbiddenError(s"'${existing.name}' already exists, and only files or directories can be added to it")
    wanted.copy(version = existing.version)
  }

  /** Restores missing files at their locked version. Never looks at refs and never touches a file that exists. */
  def install(): List[Report] = withLock {
    val locked = loadLockfile()
    verifyLockfileCurrent(loadManifest(), locked)
    val (missing, present) = locked.partition(f => !os.exists(root / f.path))
    restoreCache(missing ++ present.filter(_.incoming.nonEmpty))
    missing.foreach(f => os.copy.over(cache / "base" / f.path, root / f.path, createFolders = true))
    saveLockfile(present ++ missing.map(f => f.copy(localHash = f.baseHash)))
    missing.map(f => Report.of(f, "restored")) ++ present.map(f => Report.of(f, findState(f).label))
  }

  def update(names: List[String], mode: UpdateMode): List[Report] = withLock {
    val plan = planUpdate(names, mode)
    if (mode != UpdateMode.Force) verifyCanCreate(plan.steps.filter(_.current.isEmpty))
    val updated = plan.steps.map { step =>
      step.current match {
        case None          => (writeUpstream(step.latest, step.remote), Report.of(step.latest, "added"))
        case Some(current) => updateFile(current, step.latest, step.remote, mode)
      }
    }
    plan.orphaned.foreach(clearCache)
    saveLockfile(updated.map(_._1) ++ plan.gone ++ plan.upToDate ++ plan.unselected)
    updated.map(_._2) ++
      plan.gone.map(Report.of(_, "deleted upstream, file kept")) ++
      plan.orphaned.map(Report.of(_, "no longer in rudy.toml, file kept")) ++
      plan.upToDate.map(f => Report.of(f, findState(f).label))
  }

  /** What `update` would do, without writing anything. */
  def findOutdated(names: List[String]): List[Report] = {
    val plan = planUpdate(names, UpdateMode.Safe)
    val changed = plan.steps.flatMap { step =>
      step.current match {
        case None          => Some(Report.of(step.latest, "new"))
        case Some(current) =>
          val versions = s"${shorten(current.resolved)} → ${shorten(step.latest.resolved)}"
          UpdateAction.decide(current.baseHash, hashLocal(current.path), step.latest.baseHash, UpdateMode.Safe) match {
            case UpdateAction.Overwrite => Some(Report.of(current, s"outdated, $versions"))
            case UpdateAction.Conflict  => Some(Report.of(current, s"outdated and modified, $versions"))
            case UpdateAction.KeepDeleted if step.latest.baseHash != current.baseHash =>
              Some(Report.of(current, s"outdated and deleted, $versions"))
            case _ => None
          }
      }
    }
    changed ++ plan.gone.map(Report.of(_, "deleted upstream")) ++ plan.orphaned.map(Report.of(_, "no longer in rudy.toml"))
  }

  private def shorten(version: String): String = version.stripPrefix("sha256:").take(8)

  private def planUpdate(names: List[String], mode: UpdateMode): UpdatePlan = {
    val dependencies = loadManifest()
    val locked = loadLockfile()
    names
      .find(n => !dependencies.exists(_.name == n) && !locked.exists(_.name == n))
      .foreach(n => throw NotFoundError(s"no dependency '$n'"))

    def isSelected(name: String): Boolean = names.isEmpty || names.contains(name)
    val chosen = dependencies.filter(d => isSelected(d.name))
    val snapshots = fetchInParallel(chosen)(d => fetchIfChanged(d, locked.filter(_.name == d.name), mode))
    val now = readClock()
    val steps = chosen.flatMap(d => snapshots(d).toList.flatMap(planSteps(d, _, locked, now)))

    val offered = steps.map(_.latest.path).toSet
    val (selected, others) = locked.filterNot(f => offered(f.path)).partition(f => isSelected(f.name))
    val (tracked, orphaned) = selected.partition(f => dependencies.exists(d => d.name == f.name && d.findMapping(f.path).nonEmpty))
    val (gone, upToDate) = tracked.partition(f => chosen.exists(d => d.name == f.name && snapshots(d).nonEmpty))
    UpdatePlan(steps, gone, orphaned, upToDate, others)
  }

  private def updateFile(current: LockedFile, latest: LockedFile, remote: RemoteFile, mode: UpdateMode): (LockedFile, Report) = {
    val local = hashLocal(current.path)
    val (file, outcome) = UpdateAction.decide(current.baseHash, local, latest.baseHash, mode) match {
      case UpdateAction.Overwrite                                        => (writeUpstream(latest, remote), "updated")
      case UpdateAction.Nothing                                          => (settle(latest), "clean")
      case UpdateAction.KeepDeleted                                      => (current, "deleted, not restored")
      case UpdateAction.KeepLocal if latest.baseHash == current.baseHash =>
        (settle(latest.copy(localHash = local.getOrElse(current.localHash))), "modified, no upstream change")
      case UpdateAction.KeepLocal => (current, "kept, upstream changed")
      case UpdateAction.Conflict  =>
        writeFile(cache / "incoming" / current.path, remote)
        val incoming = Incoming(latest.resolved, latest.url, latest.fetchedAt, latest.baseHash)
        (current.copy(localHash = local.getOrElse(current.localHash), incoming = Some(incoming)), "conflict")
    }
    (
      file.copy(name = latest.name, source = latest.source, version = latest.version, upstream = latest.upstream),
      Report.of(current, outcome)
    )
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
    ProjectStatus(files, loadManifest().filterNot(d => locked.exists(_.name == d.name)))
  }

  /** Unified diffs base→local and, for a conflict, base→incoming. */
  def diff(target: String): String = withLock {
    val files = findFiles(target)
    restoreCache(files)
    files.map(diffFile).mkString
  }

  private def diffFile(file: LockedFile): String = {
    val path = file.path
    val base = (cache / "base" / path).toString
    val local = if (os.exists(root / path)) (root / path).toString else "/dev/null"
    runDiff(base, local, s"base/$path", s"local/$path") +
      file.incoming.fold("")(_ => runDiff(base, (cache / "incoming" / path).toString, s"base/$path", s"incoming/$path"))
  }

  private def runDiff(from: String, to: String, fromLabel: String, toLabel: String): String = {
    val result = os.proc("diff", "-u", "-L", fromLabel, "-L", toLabel, from, to).call(check = false)
    if (result.exitCode > 1) throw NotFoundError(s"diff failed for $toLabel")
    result.out.text()
  }

  /** Marks the conflicts of a dependency, or of one file, as resolved. */
  def resolve(target: String): List[Report] = withLock {
    val conflicts = findFiles(target).filter(_.incoming.nonEmpty)
    if (conflicts.isEmpty) throw NotFoundError(s"'$target' has no conflict")
    val resolved = conflicts.flatMap { file =>
      val local = hashLocal(file.path).getOrElse(throw NotFoundError(s"'${file.path}' does not exist"))
      file.incoming.map(i =>
        file.copy(resolved = i.resolved, url = i.url, fetchedAt = i.fetchedAt, baseHash = i.hash, localHash = local, incoming = None)
      )
    }
    restoreCache(conflicts)
    conflicts.foreach(f => os.move.over(cache / "incoming" / f.path, cache / "base" / f.path))
    saveLockfile(loadLockfile().filterNot(conflicts.contains) ++ resolved)
    resolved.map(f => Report.of(f, s"resolved, ${f.state.label}"))
  }

  def remove(name: String, force: Boolean): List[Report] = withLock {
    val files = findDependencyFiles(name)
    val changed = files.filter(f => findState(f) == FileState.Modified || findState(f) == FileState.Conflict)
    if (changed.nonEmpty && !force)
      throw ForbiddenError(s"locally modified: ${changed.map(_.path).mkString(", ")} (use --force to delete, or eject)")
    untrack(name, files)
    files.foreach(f => os.remove(root / f.path, checkExists = false))
    Report(name, None, "removed") :: files.map(Report.of(_, "deleted"))
  }

  def eject(name: String): List[Report] = withLock {
    val files = findDependencyFiles(name)
    untrack(name, files)
    Report(name, None, "no longer tracked") :: files.map(Report.of(_, "file kept"))
  }

  private def findDependencyFiles(name: String): List[LockedFile] = {
    if (!loadManifest().exists(_.name == name)) throw NotFoundError(s"no dependency '$name'")
    loadLockfile().filter(_.name == name)
  }

  private def untrack(name: String, files: List[LockedFile]): Unit = {
    os.write.over(manifestPath, Manifest.remove(os.read(manifestPath), name).toTry.get)
    saveLockfile(loadLockfile().filterNot(files.contains))
    files.foreach(clearCache)
  }

  /** The files of a dependency, or the one file at a path. A name wins, `./name` is always a path. */
  private def findFiles(target: String): List[LockedFile] = {
    val locked = loadLockfile()
    locked.filter(_.name == target) match {
      case Nil =>
        val path = ProjectPath.parse(target).toTry.get
        List(locked.find(_.path == path).getOrElse(throw NotFoundError(s"no dependency or tracked file '$target'")))
      case files => files
    }
  }

  private def fetchLatest(dependency: Dependency): Snapshot = dependency.source match {
    case repo: Repository => fetchRepo(dependency, repo, upstream.resolveVersion(repo, dependency.version))
    case source           => upstream.download(source, "", selectPaths(dependency))
  }

  private def fetchRepo(dependency: Dependency, repo: Repository, sha: String): Snapshot =
    upstream.downloadRepo(repo, sha, Some(dependency.version), selectPaths(dependency))

  private def selectPaths(dependency: Dependency): Selection = Selection(dependency.files.map(_.path))

  /** None when all files of the dependency are already locked at the latest commit. */
  private def fetchIfChanged(dependency: Dependency, locked: List[LockedFile], mode: UpdateMode): Option[Snapshot] =
    dependency.source match {
      case repo: Repository if mode != UpdateMode.Force =>
        val sha = upstream.resolveVersion(repo, dependency.version)
        def isLatest(f: LockedFile): Boolean =
          f.source == repo && f.version == dependency.version && f.resolved == sha && f.incoming.isEmpty &&
            dependency.findMapping(f.path).exists(m => f.upstream == m.path / f.path.relativeTo(m.to))
        val current = hasAllMappings(dependency, locked) && locked.forall(isLatest)
        Option.when(!current)(fetchRepo(dependency, repo, sha))
      case _ => Some(fetchLatest(dependency))
    }

  private def hasAllMappings(dependency: Dependency, locked: List[LockedFile]): Boolean =
    dependency.files.forall(m => locked.exists(_.path.startsWith(m.to)))

  private def fetchInParallel[K, V](keys: List[K])(fetch: K => V): Map[K, V] = {
    val pool = Executors.newFixedThreadPool(ParallelDownloads)
    try {
      given ExecutionContext = ExecutionContext.fromExecutor(pool)
      Await.result(Future.traverse(keys.distinct)(k => Future(k -> fetch(k))), Duration.Inf).toMap
    } finally pool.shutdown()
  }

  private def planSteps(dependency: Dependency, snapshot: Snapshot, locked: List[LockedFile], now: Instant): List[Step] =
    selectFiles(dependency, snapshot).map { (dest, remote) =>
      val current = locked.find(_.path == dest)
      Step(lockFile(dependency, dest, remote, snapshot, current, now), remote, current)
    }

  private def selectFiles(dependency: Dependency, snapshot: Snapshot): List[(os.SubPath, RemoteFile)] =
    dependency.files.flatMap { mapping =>
      val files = snapshot.files.filter(f => Selection(List(mapping.path)).includes(f.path))
      if (files.isEmpty || (snapshot.isFile && mapping.path != os.sub))
        throw NotFoundError(s"${dependency.source}: no file or directory '${mapping.path}'${snapshot.commit.fold("")(c => s" at $c")}")
      files.map { f =>
        val inside = f.path.stripPrefix(mapping.path.toString).stripPrefix("/")
        val dest = if (snapshot.isFile || inside.isEmpty) mapping.to.toString else s"${mapping.to}/$inside"
        (ProjectPath.parseDestination(dest).toTry.get, f)
      }
    }

  private def verifyCanCreate(steps: List[Step]): Unit = {
    val existing = steps.filter(s => hashLocal(s.latest.path).exists(_ != s.remote.hash)).map(_.latest.path)
    if (existing.nonEmpty) throw ForbiddenError(s"already exists with other content: ${existing.mkString(", ")} (--force overwrites)")
  }

  private def verifyLockfileCurrent(dependencies: List[Dependency], locked: List[LockedFile]): Unit = {
    def isCurrent(d: Dependency, f: LockedFile): Boolean =
      f.source == d.source && f.version == d.version && d.findMapping(f.path).nonEmpty
    val changed = dependencies.filter { d =>
      val files = locked.filter(_.name == d.name)
      !hasAllMappings(d, files) || !files.forall(isCurrent(d, _))
    }
    val stale = (changed.map(_.name) ++ locked.map(_.name).filterNot(n => dependencies.exists(_.name == n))).distinct
    if (stale.nonEmpty) throw ForbiddenError(s"$LockfileName does not match $ManifestName for ${stale.mkString(", ")}: run 'rudy update'")
  }

  private def lockFile(
      dependency: Dependency,
      dest: os.SubPath,
      remote: RemoteFile,
      snapshot: Snapshot,
      current: Option[LockedFile],
      now: Instant
  ): LockedFile = {
    val resolved = snapshot.resolve(remote)
    // The same version keeps its time, so that an update without changes leaves the lockfile as it is.
    val fetchedAt =
      current.flatMap(f => (f.resolved -> f.fetchedAt :: f.incoming.toList.map(i => i.resolved -> i.fetchedAt)).toMap.get(resolved))
    LockedFile(
      name = dependency.name,
      path = dest,
      source = dependency.source,
      version = dependency.version,
      resolved = resolved,
      upstream = ProjectPath.parse(remote.path).toTry.get,
      url = snapshot.url,
      fetchedAt = fetchedAt.getOrElse(now),
      baseHash = remote.hash,
      localHash = remote.hash,
      incoming = None
    )
  }

  private def readClock(): Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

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
    val needed = missing.groupMap((_, f, resolved, _) => (f.source, resolved))((_, f, _, _) => f.upstream)
    val snapshots = fetchInParallel(needed.keys.toList) { (source, resolved) =>
      upstream.download(source, resolved, Selection(needed((source, resolved))))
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

  private def loadManifest(): List[Dependency] = Manifest.parse(readIfExists(manifestPath)).toTry.get

  private def loadLockfile(): List[LockedFile] = Lockfile.parse(readIfExists(lockfilePath)).toTry.get

  private def readIfExists(path: os.Path): String = if (os.exists(path)) os.read(path) else ""

  private def saveLockfile(files: List[LockedFile]): Unit = {
    val temp = cache / LockfileName
    os.write.over(temp, Lockfile.render(files))
    os.move.over(temp, lockfilePath)
  }
}
