package org.bargsten.rudy

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors

import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}

import error.{DomainError, ForbiddenError, NotFoundError, UpstreamError}

/** What happened to a file of a dependency, or to the dependency as a whole. A `problem` needs the user's attention. */
final case class Report(name: String, path: Option[os.SubPath], outcome: String, problem: Boolean = false)

object Report {
  def of(file: LockedFile, outcome: String): Report = Report(file.name, Some(file.path), outcome)
}

/** A file offered by upstream, with its present lock entry if it has one. */
final private case class Step(latest: LockedFile, remote: RemoteFile, current: Option[LockedFile])

/** `gone` files were deleted upstream, `orphaned` ones are no longer in rudy.toml, `upToDate` ones needed no download. `skipped` reports
  * the dependencies that could not be fetched, their files are among the `unselected`. `vanished` are the entries of rudy.toml, by
  * dependency, of which nothing is left upstream.
  */
final private case class UpdatePlan(
    steps: List[Step],
    gone: List[LockedFile],
    orphaned: List[LockedFile],
    upToDate: List[LockedFile],
    unselected: List[LockedFile],
    skipped: List[Report],
    vanished: List[(String, List[Mapping])]
)

final case class FileStatus(file: LockedFile, state: FileState, base: Option[os.Path], incoming: Option[os.Path])

final case class ProjectStatus(files: List[FileStatus], notInstalled: List[Dependency])

object Project {
  val ManifestName = "rudy.toml"
  val LockfileName = "rudy.lock"
  val CacheDir = ".rudy"

  /** The outcome of `update` when a conflict was settled by the new upstream version. */
  val Overwritten = "overwritten, compare with git diff"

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
    val (dependency, edited) = Manifest.parse(text).toTry.get.dependencies.find(_.name == name) match {
      case None           => (wanted, Manifest.append(text, wanted).toTry.get)
      case Some(existing) => (extendDependency(existing, wanted), Manifest.addFiles(text, name, files).toTry.get)
    }
    val steps = planSteps(dependency, fetchLatest(dependency), loadLockfile(), Nil, readClock())
    if (!force) verifyCanCreate(steps, "--force")
    val installed = steps.map(s => writeUpstream(s.latest, s.remote))
    saveLockfile(loadLockfile().filterNot(f => installed.exists(_.target == f.target)) ++ installed)
    os.write.over(manifestPath, edited)
    installed.map(Report.of(_, "added"))
  }

  /** Without a version, the new files follow the one the dependency already has. */
  private def extendDependency(existing: Dependency, wanted: Dependency): Dependency = {
    val sameVersion = wanted.version == Version.Default || wanted.version == existing.version
    if (existing.source != wanted.source || !sameVersion)
      throw ForbiddenError(s"'${existing.name}' already exists with another source or version: ${existing.source}")
    if ((existing.files ++ wanted.files).exists(_.src == os.sub))
      throw ForbiddenError(s"'${existing.name}' already exists, and only files or directories can be added to it")
    wanted.copy(version = existing.version)
  }

  /** Restores missing files at their locked version. Never looks at refs and never touches a file that exists. */
  def install(): List[Report] = withLock {
    val (empty, locked) = loadLockfile().partition(_.empty)
    verifyLockfileCurrent(loadManifest(), empty ++ locked)
    val (missing, present) = locked.partition(readLocal(_).isEmpty)
    restoreCache(missing ++ present.filter(_.incoming.nonEmpty))
    missing.foreach(restoreLocal)
    saveLockfile(empty ++ present ++ missing.map(f => f.copy(localHash = f.baseHash)))
    missing.map(f => Report.of(f, "restored")) ++ present.map(f => Report.of(f, findState(f).label))
  }

  def update(names: List[String], mode: UpdateMode): List[Report] = withLock {
    val plan = planUpdate(names, mode)
    val manifest = readManifest()
    if (mode != UpdateMode.Reset) verifyCanCreate(plan.steps.filter(_.current.isEmpty), "--reset")
    verifyCommitted(plan.steps, manifest, mode)
    // First, because a renamed file may differ only in case, or take the place of a directory.
    val gone = plan.gone.map(f => dropGone(f, plan.vanished.exists((name, ms) => name == f.name && ms.exists(_.installs(f))), mode))
    val updated = plan.steps.map { step =>
      step.current match {
        case None          => (writeUpstream(step.latest, step.remote), Report.of(step.latest, "added"))
        case Some(current) => updateFile(current, step.latest, step.remote, manifest.chooseMode(step.latest.name, mode))
      }
    }
    plan.orphaned.foreach(clearCache)
    saveLockfile(updated.map(_._1) ++ gone.flatMap(_._1) ++ plan.upToDate ++ plan.unselected)
    updated.map(_._2) ++
      gone.map(_._2) ++
      plan.orphaned.filterNot(_.empty).map(Report.of(_, "no longer in rudy.toml, file kept")) ++
      plan.upToDate.map(f => Report.of(f, findState(f).label)) ++
      plan.skipped
  }

  /** Deletes a file that upstream no longer has. A modified one stays, but is no longer tracked. When its entry in rudy.toml has nothing
    * left upstream, the lockfile remembers the file as empty, to tell the entry from a typo.
    */
  private def dropGone(file: LockedFile, vanished: Boolean, mode: UpdateMode): (Option[LockedFile], Report) =
    if (file.empty) (Option.when(vanished)(file), Report.of(file, s"gone upstream, still listed in $ManifestName"))
    else if (mode == UpdateMode.Keep) (Some(file), Report.of(file, "deleted upstream, kept"))
    else {
      clearCache(file)
      val remembered = Option.when(vanished)(file.copy(empty = true, incoming = None))
      if (mode == UpdateMode.Reset || hashLocal(file).forall(_ == file.baseHash)) {
        deleteLocal(file)
        (remembered, Report.of(file, "deleted, no longer upstream"))
      } else (remembered, Report.of(file, "no longer upstream, modified: kept, but no longer tracked"))
    }

  /** What `update` would do, without writing anything. */
  def findOutdated(names: List[String]): List[Report] = {
    val plan = planUpdate(names, UpdateMode.Safe)
    val changed = plan.steps.flatMap { step =>
      step.current match {
        case None          => Some(Report.of(step.latest, "new"))
        case Some(current) =>
          val versions = s"${shorten(current.resolved)} → ${shorten(step.latest.resolved)}"
          UpdateAction.decide(current.baseHash, hashLocal(current), step.latest.baseHash, UpdateMode.Safe) match {
            case UpdateAction.Overwrite => Some(Report.of(current, s"outdated, $versions"))
            case UpdateAction.Conflict  => Some(Report.of(current, s"outdated and modified, $versions"))
            case UpdateAction.KeepDeleted if step.latest.baseHash != current.baseHash =>
              Some(Report.of(current, s"outdated and deleted, $versions"))
            case _ => None
          }
      }
    }
    changed ++ plan.gone.filterNot(_.empty).map(Report.of(_, "deleted upstream")) ++
      plan.orphaned.filterNot(_.empty).map(Report.of(_, "no longer in rudy.toml")) ++
      plan.skipped
  }

  private def shorten(version: String): String = version.stripPrefix("sha256:").take(8)

  private def planUpdate(names: List[String], mode: UpdateMode): UpdatePlan = {
    val dependencies = loadManifest()
    val locked = loadLockfile()
    names
      .find(n => !dependencies.exists(_.name == n) && !locked.exists(_.name == n))
      .foreach(n => throw NotFoundError(s"no dependency '$n'"))

    def isSelected(name: String): Boolean = names.isEmpty || names.contains(name)
    val now = readClock()
    // None when nothing changed. A dependency that fails does not hold up the others.
    def planDependency(d: Dependency): Either[DomainError, Option[List[Step]]] = {
      val own = locked.filter(_.name == d.name)
      try Right(fetchIfChanged(d, own, mode).map(planSteps(d, _, locked, own, now)))
      catch { case e: DomainError => Left(e) }
    }
    val planned = fetchInParallel(dependencies.filter(d => isSelected(d.name)))(planDependency).toList.sortBy(_._1.name)
    val failed = planned.collect { case (d, Left(e)) => d -> e }
    val chosen = planned.collect { case (d, Right(steps)) => d -> steps }
    val steps = chosen.flatMap(_._2.toList.flatten)

    val offered = steps.map(_.latest.target).toSet
    val (selected, others) = locked
      .filterNot(f => offered(f.target))
      .partition(f => isSelected(f.name) && !failed.exists((d, _) => d.name == f.name || d.findMapping(f).nonEmpty))
    val (tracked, orphaned) = selected.partition(f => dependencies.exists(d => d.name == f.name && d.findMapping(f).nonEmpty))
    val (gone, upToDate) = tracked.partition(f => chosen.exists((d, steps) => d.name == f.name && steps.nonEmpty))
    // Damaged markers must show before the first file is written.
    (steps.map(_.latest) ++ upToDate ++ gone).foreach(readLocal)
    val skipped = failed.map((d, e) => Report(d.name, None, s"skipped, ${e.msg}", problem = true))
    val vanished = chosen.flatMap((d, steps) => steps.map(s => d.name -> findVanished(d, s))).filter(_._2.nonEmpty)
    UpdatePlan(steps, gone, orphaned, upToDate, others, skipped, vanished)
  }

  private def findVanished(dependency: Dependency, steps: List[Step]): List[Mapping] =
    dependency.files.filterNot(m => steps.exists(s => m.installs(s.latest)))

  private def updateFile(current: LockedFile, latest: LockedFile, remote: RemoteFile, mode: UpdateMode): (LockedFile, Report) = {
    val local = hashLocal(current)
    val action = UpdateAction.decide(current.baseHash, local, latest.baseHash, mode)
    val (file, outcome) = action match {
      case UpdateAction.Overwrite         => (writeUpstream(latest, remote), "updated")
      case UpdateAction.OverwriteConflict => (writeUpstream(latest, remote), Overwritten)
      case UpdateAction.Nothing           => (settle(latest), "clean")
      case UpdateAction.KeepDeleted       =>
        // Another range has another base, which the deleted file never had.
        (if (current.snippet == latest.snippet) current else settle(latest), "deleted, not restored")
      case UpdateAction.KeepLocal if latest.baseHash == current.baseHash =>
        (settle(latest.copy(localHash = local.getOrElse(current.localHash))), "modified, no upstream change")
      case UpdateAction.KeepLocal => (current, "kept, upstream changed")
      case UpdateAction.Conflict  =>
        writeFile(findCached("incoming", current), remote)
        val incoming = Incoming(latest.resolved, latest.url, latest.fetchedAt, latest.baseHash)
        (current.copy(localHash = local.getOrElse(current.localHash), incoming = Some(incoming), snippet = latest.snippet), "conflict")
    }
    (
      file.copy(name = latest.name, source = latest.source, version = latest.version, upstream = latest.upstream),
      Report.of(current, outcome).copy(problem = action == UpdateAction.Conflict || action == UpdateAction.OverwriteConflict)
    )
  }

  def readStatus(): ProjectStatus = {
    val locked = loadLockfile()
    val files = locked.map { f =>
      FileStatus(
        f,
        findState(f),
        Some(findCached("base", f)).filter(os.exists),
        Some(findCached("incoming", f)).filter(p => f.incoming.nonEmpty && os.exists(p))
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
    val path = if (file.snippet.isBlock) s"${file.path} [${file.name}]" else file.path.toString
    val base = findCached("base", file).toString
    val local = readLocal(file) match {
      case None                               => "/dev/null"
      case Some(text) if file.snippet.isBlock =>
        val copy = findCached("local", file)
        os.write.over(copy, text, createFolders = true)
        copy.toString
      case _ => (root / file.path).toString
    }
    runDiff(base, local, s"base/$path", s"local/$path") +
      file.incoming.fold("")(_ => runDiff(base, findCached("incoming", file).toString, s"base/$path", s"incoming/$path"))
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
      val local = hashLocal(file).getOrElse(throw NotFoundError(s"'${file.path}' does not exist"))
      file.incoming.map(i =>
        file.copy(resolved = i.resolved, url = i.url, fetchedAt = i.fetchedAt, baseHash = i.hash, localHash = local, incoming = None)
      )
    }
    restoreCache(conflicts)
    conflicts.foreach(f => os.move.over(findCached("incoming", f), findCached("base", f)))
    saveLockfile(loadLockfile().filterNot(conflicts.contains) ++ resolved)
    resolved.map(f => Report.of(f, s"resolved, ${f.state.label}"))
  }

  def remove(name: String, force: Boolean): List[Report] = withLock {
    val files = findDependencyFiles(name)
    val changed = files.filter(f => findState(f) == FileState.Modified || findState(f) == FileState.Conflict)
    if (changed.nonEmpty && !force)
      throw ForbiddenError(s"locally modified: ${changed.map(_.path).mkString(", ")} (use --force to delete, or eject)")
    untrack(name, files)
    val installed = files.filterNot(_.empty)
    installed.foreach(deleteLocal)
    Report(name, None, "removed") :: installed.map(Report.of(_, "deleted"))
  }

  def eject(name: String): List[Report] = withLock {
    val files = findDependencyFiles(name)
    files.foreach(readLocal)
    untrack(name, files)
    files.filter(_.snippet.isBlock).foreach(f => editLocal(f)(Block.removeMarkers(_, f.name, f.path)))
    Report(name, None, "no longer tracked") ::
      files.filterNot(_.empty).map(f => Report.of(f, if (f.snippet.isBlock) "text kept, markers removed" else "file kept"))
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
    val locked = loadLockfile().filterNot(_.empty)
    locked.filter(_.name == target) match {
      case Nil =>
        val path = ProjectPath.parse(target).toTry.get
        val files = locked.filter(_.path == path)
        if (files.isEmpty) throw NotFoundError(s"no dependency or tracked file '$target'")
        files
      case files => files
    }
  }

  private def fetchLatest(dependency: Dependency): Snapshot = dependency.source match {
    case repo: Repository => fetchRepo(dependency, repo, upstream.resolveVersion(repo, dependency.version))
    case source           => upstream.download(source, "", selectPaths(dependency))
  }

  private def fetchRepo(dependency: Dependency, repo: Repository, sha: String): Snapshot =
    upstream.downloadRepo(repo, sha, Some(dependency.version), selectPaths(dependency))

  private def selectPaths(dependency: Dependency): Selection = Selection(dependency.files.map(_.src))

  /** None when all files of the dependency are already locked at the latest commit. */
  private def fetchIfChanged(dependency: Dependency, locked: List[LockedFile], mode: UpdateMode): Option[Snapshot] =
    dependency.source match {
      case repo: Repository if mode != UpdateMode.Reset =>
        val sha = upstream.resolveVersion(repo, dependency.version)
        def isLatest(f: LockedFile): Boolean =
          f.source == repo && f.version == dependency.version && f.resolved == sha && f.incoming.isEmpty &&
            dependency.findMapping(f).exists(m => f.snippet == m.snippet && f.upstream == m.src / f.path.relativeTo(m.dst))
        val current = hasAllMappings(dependency, locked) && locked.forall(isLatest)
        Option.when(!current)(fetchRepo(dependency, repo, sha))
      case _ => Some(fetchLatest(dependency))
    }

  private def hasAllMappings(dependency: Dependency, locked: List[LockedFile]): Boolean =
    dependency.files.forall(m => locked.exists(m.installs))

  private def fetchInParallel[K, V](keys: List[K])(fetch: K => V): Map[K, V] = {
    val pool = Executors.newFixedThreadPool(ParallelDownloads)
    try {
      given ExecutionContext = ExecutionContext.fromExecutor(pool)
      Await.result(Future.traverse(keys.distinct)(k => Future(k -> fetch(k))), Duration.Inf).toMap
    } finally pool.shutdown()
  }

  /** `installed` are the files the dependency already has. */
  private def planSteps(
      dependency: Dependency,
      snapshot: Snapshot,
      locked: List[LockedFile],
      installed: List[LockedFile],
      now: Instant
  ): List[Step] =
    selectFiles(dependency, snapshot, installed).map { (dest, whole, snippet) =>
      val target = (dest, Option.when(snippet.isBlock)(dependency.name))
      // A file that comes back is new, unless a modified copy is still here.
      val current = locked.find(_.target == target).filter(f => !f.empty || readLocal(f).nonEmpty).map(_.copy(empty = false))
      val remote = snippet.extract(whole)
      val file = lockFile(dependency, dest, whole, snapshot, current, now)
      Step(file.copy(baseHash = remote.hash, localHash = remote.hash, snippet = snippet), remote, current)
    }

  private def selectFiles(
      dependency: Dependency,
      snapshot: Snapshot,
      installed: List[LockedFile]
  ): List[(os.SubPath, RemoteFile, Snippet)] =
    dependency.files.flatMap { mapping =>
      val files = snapshot.files.filter(f => Selection(List(mapping.src)).includes(f.path))
      // What was installed from here has vanished upstream. What never was is a typo.
      val wasInstalled = installed.exists(f =>
        f.source == dependency.source && mapping.installs(f) && f.upstream == mapping.src / f.path.relativeTo(mapping.dst)
      )
      if ((files.isEmpty && !wasInstalled) || (snapshot.isFile && mapping.src != os.sub))
        throw NotFoundError(s"${dependency.source}: no file or directory '${mapping.src}'${snapshot.commit.fold("")(c => s" at $c")}")
      if (files.nonEmpty && !mapping.snippet.isEmpty && !snapshot.isFile && !files.exists(_.path == mapping.src.toString))
        throw ForbiddenError(s"${dependency.name}: '${
            if (mapping.src == os.sub) dependency.source else mapping.src
          }' is a directory: range, indent and block need a single file")
      files.map { f =>
        val inside = f.path.stripPrefix(mapping.src.toString).stripPrefix("/")
        val dest = if (snapshot.isFile || inside.isEmpty) mapping.dst.toString else s"${mapping.dst}/$inside"
        (ProjectPath.parseDestination(dest).toTry.get, f, mapping.snippet)
      }
    }

  /** Git is the only place where the overwritten version survives, so it must be there. */
  private def verifyCommitted(steps: List[Step], manifest: Manifest, mode: UpdateMode): Unit = {
    val overwritten = for {
      step <- steps
      current <- step.current
      action = UpdateAction.decide(current.baseHash, hashLocal(current), step.latest.baseHash, manifest.chooseMode(step.latest.name, mode))
      if action == UpdateAction.OverwriteConflict
    } yield current.path
    val unsaved = overwritten.distinct.filterNot(p => Git.isCommitted(root / p))
    if (unsaved.nonEmpty)
      throw ForbiddenError(
        s"would overwrite changes that are not committed to git: ${unsaved.mkString(", ")} (commit them first, or use --keep)"
      )
  }

  private def verifyCanCreate(steps: List[Step], option: String): Unit = {
    // An empty pair of markers shows where the user wants the block.
    def isFree(step: Step): Boolean =
      readLocal(step.latest).forall(c => toHash(c) == step.remote.hash || (step.latest.snippet.isBlock && c.isEmpty))
    val existing = steps.filterNot(isFree).map(_.latest.path)
    if (existing.nonEmpty) throw ForbiddenError(s"already exists with other content: ${existing.mkString(", ")} ($option overwrites)")
  }

  private def verifyLockfileCurrent(dependencies: List[Dependency], locked: List[LockedFile]): Unit = {
    def isCurrent(d: Dependency, f: LockedFile): Boolean =
      f.source == d.source && f.version == d.version && d.findMapping(f).exists(_.snippet == f.snippet)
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
    if (file.snippet.isBlock) writeBlock(file, remote.content) else writeFile(root / file.path, remote)
    writeFile(findCached("base", file), remote)
    settle(file)
  }

  /** Drops an incoming version that is no longer in conflict. */
  private def settle(file: LockedFile): LockedFile = {
    os.remove(findCached("incoming", file), checkExists = false)
    file
  }

  private def writeBlock(file: LockedFile, content: Array[Byte]): Unit =
    editLocal(file)(Block.write(_, file.name, file.path, Snippet.decode(content, file.path.toString), file.snippet))

  private def editLocal(file: LockedFile)(edit: String => String): Unit = {
    val path = root / file.path
    val text = if (os.exists(path)) Snippet.decode(os.read.bytes(path), file.path.toString) else ""
    val edited = edit(text)
    if (edited != text) os.write.over(path, edited, createFolders = true)
  }

  private def restoreLocal(file: LockedFile): Unit = {
    val base = findCached("base", file)
    if (file.snippet.isBlock) writeBlock(file, os.read.bytes(base))
    else os.copy.over(base, root / file.path, createFolders = true)
  }

  /** A file with nothing left but the block goes with it. */
  private def deleteLocal(file: LockedFile): Unit =
    if (!file.snippet.isBlock) os.remove(root / file.path, checkExists = false)
    else if (readLocal(file).nonEmpty) {
      editLocal(file)(Block.remove(_, file.name, file.path))
      if (os.read(root / file.path).isBlank) os.remove(root / file.path)
    }

  /** The present content of a file or block. None when it was deleted. */
  private def readLocal(file: LockedFile): Option[Array[Byte]] = {
    val path = root / file.path
    if (!os.exists(path)) None
    else {
      val content = os.read.bytes(path)
      if (file.snippet.isBlock) Block.read(Snippet.decode(content, file.path.toString), file.name, file.path).map(_.getBytes("UTF-8"))
      else Some(content)
    }
  }

  /** `kind` is base, incoming or local. Blocks are kept apart: several may belong to one file. */
  private def findCached(kind: String, file: LockedFile): os.Path =
    if (file.snippet.isBlock) cache / "blocks" / file.name / kind / file.path else cache / kind / file.path

  private def writeFile(path: os.Path, remote: RemoteFile): Unit = {
    os.write.over(path, remote.content, createFolders = true)
    if (remote.executable) path.toIO.setExecutable(true, false)
  }

  /** Downloads the base and incoming versions that are missing from the cache, at their locked version. */
  private def restoreCache(files: List[LockedFile]): Unit = {
    val wanted = files.flatMap { f =>
      (findCached("base", f), f, f.resolved, f.baseHash) ::
        f.incoming.toList.map(i => (findCached("incoming", f), f, i.resolved, i.hash))
    }
    val missing = wanted.filterNot((path, _, _, hash) => hashFile(path).contains(hash))
    val needed = missing.groupMap((_, f, resolved, _) => (f.source, resolved))((_, f, _, _) => f.upstream)
    val snapshots = fetchInParallel(needed.keys.toList) { (source, resolved) =>
      upstream.download(source, resolved, Selection(needed((source, resolved))))
    }
    val found = missing.map { (path, f, resolved, hash) =>
      val remote = snapshots((f.source, resolved)).files
        .find(r => ProjectPath.parse(r.path).contains(f.upstream))
        .map(f.snippet.extract)
        .filter(_.hash == hash)
        .getOrElse(throw UpstreamError(s"${f.path}: ${f.source} no longer serves the locked content: run 'rudy update'"))
      (path, remote)
    }
    found.foreach(writeFile)
  }

  private def clearCache(file: LockedFile): Unit =
    List("base", "incoming", "local").foreach(kind => os.remove(findCached(kind, file), checkExists = false))

  private def withLock[A](run: => A): A = {
    os.write.over(cache / ".gitignore", "*\n", createFolders = true)
    ProjectLock.withLock(cache / "lock")(run)
  }

  private def findState(file: LockedFile): FileState = FileState.of(file, hashLocal(file))

  private def hashLocal(file: LockedFile): Option[String] = readLocal(file).map(toHash)

  private def hashFile(path: os.Path): Option[String] =
    Option.when(os.exists(path))(toHash(os.read.bytes(path)))

  private def toHash(content: Array[Byte]): String = s"sha256:${Sha256.toHex(content)}"

  private def readManifest(): Manifest = Manifest.parse(readIfExists(manifestPath)).toTry.get

  private def loadManifest(): List[Dependency] = readManifest().dependencies

  private def loadLockfile(): List[LockedFile] = Lockfile.parse(readIfExists(lockfilePath)).toTry.get

  private def readIfExists(path: os.Path): String = if (os.exists(path)) os.read(path) else ""

  private def saveLockfile(files: List[LockedFile]): Unit = {
    val temp = cache / LockfileName
    os.write.over(temp, Lockfile.render(files))
    os.move.over(temp, lockfilePath)
  }
}
