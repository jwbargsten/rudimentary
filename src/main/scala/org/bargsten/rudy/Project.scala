package org.bargsten.rudy

import java.nio.file.Files
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors

import scala.annotation.tailrec
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}

import error.{DomainError, ForbiddenError, NotFoundError, UpstreamError}

/** What happened to a file of a dependency, or to the dependency as a whole. A `problem` needs the user's attention. */
final case class Report(name: String, path: Option[os.SubPath], outcome: String, problem: Boolean = false)

object Report {
  def of(file: LockedFile, outcome: String): Report = Report(file.name, Some(file.path), outcome)
}

/** A file offered by upstream, with its present lock entry if it has one. `adopted` marks an untracked file that is already here with other
  * content and stays: the modified copy of a file that was gone and comes back, or any with `--keep`.
  */
final private case class Step(latest: LockedFile, remote: RemoteFile, current: Option[LockedFile], adopted: Boolean) {
  def isNew: Boolean = current.isEmpty && !adopted
}

/** `gone` files were deleted upstream, those `deleted` go here too. `orphaned` ones are no longer in rudy.toml, `upToDate` ones needed no
  * download. `skipped` reports the dependencies that could not be fetched or have something in the way, their files are among the
  * `unselected`. `stillEmpty` are the `empty` entries that were known.
  */
final private case class UpdatePlan(
    steps: List[Step],
    gone: List[LockedFile],
    deleted: List[LockedFile],
    orphaned: List[LockedFile],
    upToDate: List[LockedFile],
    unselected: List[LockedFile],
    skipped: List[Report],
    empty: List[EmptyEntry],
    stillEmpty: List[EmptyEntry]
)

final case class FileStatus(file: LockedFile, state: FileState, base: Option[os.Path], incoming: Option[os.Path])

final case class ProjectStatus(files: List[FileStatus], empty: List[EmptyEntry], notInstalled: List[Dependency])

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
      case None           => (wanted, Manifest.add(text, wanted).toTry.get)
      case Some(existing) => (extendDependency(existing, wanted), Manifest.addFiles(text, name, files).toTry.get)
    }
    val lockfile = loadLockfile()
    val steps = planSteps(dependency, fetchLatest(dependency), lockfile, Lockfile(Nil, Nil), readClock())
    verifyNoObstacles(steps.flatMap(findObstacle(_, Nil, Option.unless(force)("--force overwrites it"))))
    val installed = steps.map(s => writeUpstream(s.latest, s.remote))
    saveLockfile(lockfile.copy(files = lockfile.files.filterNot(f => installed.exists(_.target == f.target)) ++ installed))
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
    val lockfile = loadLockfile()
    verifyLockfileCurrent(loadManifest(), lockfile)
    val (missing, present) = lockfile.files.partition(readLocal(_).isEmpty)
    verifyNoObstacles(missing.flatMap(findBlockedPath(_, Nil)))
    restoreCache(missing.map(f => ("base", f, f.base)))
    missing.foreach(restoreLocal)
    missing.map(f => Report.of(f, "restored")) ++ present.map(f => Report.of(f, findState(f).label))
  }

  def update(names: List[String], mode: UpdateMode): List[Report] = withLock {
    val plan = planUpdate(names, mode)
    val manifest = readManifest()
    verifyCommitted(plan.steps, manifest, mode)
    // First, because a renamed file may differ only in case, or take the place of a directory.
    plan.orphaned.foreach(clearCache)
    val gone = plan.gone.map(f => dropGone(f, plan.deleted.contains(f), mode))
    val updated = plan.steps.map { step =>
      if (step.isNew) (writeUpstream(step.latest, step.remote), Report.of(step.latest, "added"))
      else updateFile(step, manifest.chooseMode(step.latest.name, mode))
    }
    saveLockfile(Lockfile(updated.map(_._1) ++ gone.flatMap(_._1) ++ plan.upToDate ++ plan.unselected, plan.empty))
    updated.map(_._2) ++
      gone.map(_._2) ++
      plan.orphaned.map(Report.of(_, "no longer in rudy.toml, file kept")) ++
      plan.upToDate.map(f => Report.of(f, findState(f).label)) ++
      plan.stillEmpty.map(e => Report(e.name, Some(e.mapping.dst), s"gone upstream, still listed in $ManifestName")) ++
      plan.skipped
  }

  private def isDeletable(gone: LockedFile, mode: UpdateMode): Boolean =
    mode == UpdateMode.Reset || (mode != UpdateMode.Keep && hashLocal(gone).forall(_ == gone.base.hash))

  /** Deletes a file that upstream no longer has. A modified one stays, but is no longer tracked. */
  private def dropGone(file: LockedFile, deletable: Boolean, mode: UpdateMode): (Option[LockedFile], Report) =
    if (mode == UpdateMode.Keep) (Some(file), Report.of(file, "deleted upstream, kept"))
    else {
      clearCache(file)
      if (deletable) {
        deleteLocal(file)
        (None, Report.of(file, "deleted, no longer upstream"))
      } else (None, Report.of(file, "no longer upstream, modified: kept, but no longer tracked"))
    }

  /** What `update` would do, without writing anything. */
  def findOutdated(names: List[String]): List[Report] = {
    val plan = planUpdate(names, UpdateMode.Safe)
    val changed = plan.steps.flatMap { step =>
      step.current match {
        case None          => Some(Report.of(step.latest, "new"))
        case Some(current) =>
          val versions = s"${current.base.label} → ${step.latest.base.label}"
          decide(step, UpdateMode.Safe) match {
            case UpdateAction.Overwrite => Some(Report.of(current, s"outdated, $versions"))
            case UpdateAction.Conflict  => Some(Report.of(current, s"outdated and modified, $versions"))
            case UpdateAction.KeepDeleted if step.latest.base.hash != current.base.hash =>
              Some(Report.of(current, s"outdated and deleted, $versions"))
            case _ =>
              Option.when(changesMode(current, step.latest.base))(Report.of(current, s"outdated, ${describeMode(step.latest.base)}"))
          }
      }
    }
    changed ++ plan.gone.map(Report.of(_, "deleted upstream")) ++
      plan.orphaned.map(Report.of(_, "no longer in rudy.toml")) ++
      plan.skipped
  }

  private def planUpdate(names: List[String], mode: UpdateMode): UpdatePlan = {
    val dependencies = loadManifest()
    val lockfile = loadLockfile()
    val locked = lockfile.files
    names
      .find(n => !dependencies.exists(_.name == n) && !locked.exists(_.name == n))
      .foreach(n => throw NotFoundError(s"no dependency '$n'"))

    def isSelected(name: String): Boolean = names.isEmpty || names.contains(name)
    val now = readClock()
    // None when nothing changed. A dependency that fails does not hold up the others.
    def planDependency(d: Dependency): Either[DomainError, Option[(Origin, List[Step])]] =
      try
        Right(fetchIfChanged(d, lockfile, mode).map { snapshot =>
          (
            Origin(d.source, d.version, snapshot.commit, now),
            planSteps(d, snapshot, lockfile, lockfile, now)
              .map(s => if (mode == UpdateMode.Keep && isOccupied(s)) s.copy(adopted = true) else s)
          )
        })
      catch { case e: DomainError => Left(e) }
    val planned = fetchInParallel(dependencies.filter(d => isSelected(d.name)))(planDependency).toList.sortBy(_._1.name)

    // What is skipped deletes nothing either, which may leave something in the way of another dependency.
    @tailrec
    def skipBlocked(planned: List[Planned]): UpdatePlan = {
      val plan = assemblePlan(planned, dependencies, lockfile, isSelected, mode)
      val waiver = Option.when(mode != UpdateMode.Reset)("--keep keeps it, --reset overwrites it")
      val written = plan.steps.filter(s => s.isNew || mode == UpdateMode.Reset)
      val obstacles = written.flatMap(s => findObstacle(s, plan.deleted, waiver).map(s.latest.name -> _)).groupMap(_._1)(_._2)
      if (obstacles.isEmpty) plan
      else
        skipBlocked(planned.map { (d, result) => (d, obstacles.get(d.name).fold(result)(o => Left(ForbiddenError(o.mkString(", "))))) })
    }
    skipBlocked(planned)
  }

  /** What was fetched for a dependency: nothing if it has not changed, or an error. */
  private type Planned = (Dependency, Either[DomainError, Option[(Origin, List[Step])]])

  private def assemblePlan(
      planned: List[Planned],
      dependencies: List[Dependency],
      lockfile: Lockfile,
      isSelected: String => Boolean,
      mode: UpdateMode
  ): UpdatePlan = {
    val locked = lockfile.files
    val failed = planned.collect { case (d, Left(e)) => d -> e }
    val chosen = planned.collect { case (d, Right(steps)) => d -> steps }
    val steps = chosen.flatMap(_._2.toList.flatMap(_._2))

    val offered = steps.map(_.latest.target).toSet
    val (selected, others) = locked
      .filterNot(f => offered(f.target))
      .partition(f => isSelected(f.name) && !failed.exists((d, _) => d.name == f.name || d.findMapping(f).nonEmpty))
    val (tracked, orphaned) = selected.partition(f => dependencies.exists(d => d.name == f.name && d.findMapping(f).nonEmpty))
    val (vanished, upToDate) = tracked.partition(f => chosen.exists((d, steps) => d.name == f.name && steps.nonEmpty))
    // On a disk that ignores case, an adopted copy may be the vanished file under its new name.
    val gone = vanished.filterNot(f => steps.exists(s => s.adopted && isSameFile(root / f.path, root / s.latest.path)))
    // Damaged markers must show before the first file is written.
    (steps.map(_.latest) ++ upToDate ++ gone).foreach(readLocal)
    val skipped = failed.map((d, e) => Report(d.name, None, s"skipped, ${e.msg}", problem = true))

    // Entries with nothing upstream and no files kept here. Known ones stay as they are when nothing was fetched.
    val fetched = chosen.collect { case (d, Some((origin, steps))) => (d, origin, steps) }
    val empty = fetched.flatMap { (d, origin, steps) =>
      val left = steps.map(_.latest) ++ (if (mode == UpdateMode.Keep) gone.filter(_.name == d.name) else Nil)
      d.files.filterNot(m => left.exists(m.installs)).map(m => EmptyEntry(d.name, keepFetchTime(origin, d.name, None, lockfile), m))
    }
    val known = lockfile.empty.filter { e =>
      !fetched.exists((d, _, _) => d.name == e.name) && (dependencies.exists(_.name == e.name) || !isSelected(e.name) || failed.nonEmpty)
    }
    val stillEmpty = (empty ++ known).filter { e =>
      isSelected(e.name) && !failed.exists((d, _) => d.name == e.name) && dependencies.exists(d =>
        d.name == e.name && d.wasEmpty(e.mapping, lockfile)
      )
    }
    UpdatePlan(steps, gone, gone.filter(isDeletable(_, mode)), orphaned, upToDate, others, skipped, empty ++ known, stillEmpty)
  }

  private def decide(step: Step, mode: UpdateMode): UpdateAction = {
    // The base of an adopted file is no longer known, so its copy counts as modified.
    val base = step.current.fold("")(_.base.hash)
    UpdateAction.decide(base, hashLocal(step.current.getOrElse(step.latest)), step.latest.base.hash, mode)
  }

  private def updateFile(step: Step, mode: UpdateMode): (LockedFile, Report) = {
    val latest = step.latest
    val action = decide(step, mode)
    val changedMode = step.current.exists(changesMode(_, latest.base))
    val (file, outcome) = (action, step.current) match {
      case (UpdateAction.Nothing | UpdateAction.KeepLocal, Some(current)) if changedMode && mode == UpdateMode.Keep =>
        (current.copy(name = latest.name), "kept, upstream changed")
      case (UpdateAction.Nothing, _) if changedMode => (adoptBase(latest, step.remote), s"updated, ${describeMode(latest.base)}")
      case (UpdateAction.KeepLocal, Some(current)) if changedMode && latest.base.hash == current.base.hash =>
        (adoptBase(latest, step.remote), s"modified, ${describeMode(latest.base)}")
      case (UpdateAction.Overwrite, _)                            => (writeUpstream(latest, step.remote), "updated")
      case (UpdateAction.OverwriteConflict, _)                    => (writeUpstream(latest, step.remote), Overwritten)
      case (UpdateAction.Nothing, _)                              => (adoptBase(latest, step.remote), "clean")
      case (UpdateAction.KeepDeleted, _)                          => (adoptBase(latest, step.remote), "deleted, not restored")
      case (UpdateAction.KeepLocal | UpdateAction.Conflict, None) =>
        (adoptBase(latest, step.remote), "already exists with other content, your copy kept: compare with rudy diff")
      case (UpdateAction.KeepLocal, Some(current)) if latest.base.hash == current.base.hash =>
        (adoptBase(latest, step.remote), "modified, no upstream change")
      case (UpdateAction.KeepLocal, Some(current)) => (current.copy(name = latest.name), "kept, upstream changed")
      case (UpdateAction.Conflict, Some(current))  =>
        writeCached("incoming", latest, step.remote)
        (current.copy(name = latest.name, incoming = Some(latest.base)), "conflict")
    }
    if (changedMode && file.base == latest.base) writeMode(latest)
    (file, Report.of(latest, outcome).copy(problem = action == UpdateAction.Conflict || action == UpdateAction.OverwriteConflict))
  }

  /** Whether upstream changed the executable bit, and the file here does not have the new one yet. The user's own bit stays otherwise. */
  private def changesMode(current: LockedFile, latest: LockedVersion): Boolean = {
    val path = root / current.path
    !current.isBlock && current.base.executable != latest.executable && os.isFile(path) && path.toIO.canExecute != latest.executable
  }

  private def writeMode(file: LockedFile): Unit = (root / file.path).toIO.setExecutable(file.base.executable, false)

  private def describeMode(version: LockedVersion): String = if (version.executable) "now executable" else "no longer executable"

  def readStatus(): ProjectStatus = {
    val lockfile = loadLockfile()
    val files = lockfile.files.map { f =>
      FileStatus(
        f,
        findState(f),
        Some(findCached("base", f)).filter(os.exists),
        Some(findCached("incoming", f)).filter(p => f.incoming.nonEmpty && os.exists(p))
      )
    }
    ProjectStatus(
      files,
      lockfile.empty,
      loadManifest().filterNot(d => lockfile.files.exists(_.name == d.name) || lockfile.empty.exists(_.name == d.name))
    )
  }

  /** Unified diffs base→local and, for a conflict, base→incoming. */
  def diff(target: String): String = withLock {
    val files = findFiles(target)
    restoreCache(files.flatMap(f => ("base", f, f.base) :: f.incoming.toList.map(("incoming", f, _))))
    files.map(diffFile).mkString
  }

  private def diffFile(file: LockedFile): String = {
    val path = if (file.isBlock) s"${file.path} [${file.name}]" else file.path.toString
    val base = findCached("base", file).toString
    val local = readLocal(file) match {
      case None                       => "/dev/null"
      case Some(text) if file.isBlock =>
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
    // The base is not needed, and may no longer be available.
    restoreCache(conflicts.flatMap(f => f.incoming.map(("incoming", f, _))))
    conflicts.foreach(f => os.move.over(findCached("incoming", f), findCached("base", f), createFolders = true))
    val resolved = conflicts.map(f => f.copy(base = f.latest, incoming = None))
    conflicts.zip(resolved).foreach((old, file) => if (changesMode(old, file.base)) writeMode(file))
    val lockfile = loadLockfile()
    saveLockfile(lockfile.copy(files = lockfile.files.filterNot(conflicts.contains) ++ resolved))
    resolved.map(f => Report.of(f, s"resolved, ${findState(f).label}"))
  }

  def remove(name: String, force: Boolean): List[Report] = withLock {
    val files = findDependencyFiles(name)
    val changed = files.filter(f => findState(f) == FileState.Modified || findState(f) == FileState.Conflict)
    if (changed.nonEmpty && !force)
      throw ForbiddenError(s"locally modified: ${changed.map(_.path).mkString(", ")} (use --force to delete, or eject)")
    untrack(name, files)
    files.foreach(deleteLocal)
    Report(name, None, "removed") :: files.map(Report.of(_, "deleted"))
  }

  def eject(name: String): List[Report] = withLock {
    val files = findDependencyFiles(name)
    files.foreach(readLocal)
    untrack(name, files)
    files.filter(_.isBlock).foreach(f => editLocal(f)(Block.removeMarkers(_, f.name, f.path)))
    Report(name, None, "no longer tracked") ::
      files.map(f => Report.of(f, if (f.isBlock) "text kept, markers removed" else "file kept"))
  }

  private def findDependencyFiles(name: String): List[LockedFile] = {
    if (!loadManifest().exists(_.name == name)) throw NotFoundError(s"no dependency '$name'")
    loadLockfile().files.filter(_.name == name)
  }

  private def untrack(name: String, files: List[LockedFile]): Unit = {
    os.write.over(manifestPath, Manifest.remove(os.read(manifestPath), name).toTry.get)
    val lockfile = loadLockfile()
    saveLockfile(Lockfile(lockfile.files.filterNot(_.name == name), lockfile.empty.filterNot(_.name == name)))
    files.foreach(clearCache)
  }

  /** The files of a dependency, or the one file at a path. A name wins, `./name` is always a path. */
  private def findFiles(target: String): List[LockedFile] = {
    val locked = loadLockfile().files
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
    case source           => upstream.download(source, None, selectPaths(dependency))
  }

  private def fetchRepo(dependency: Dependency, repo: Repository, sha: String): Snapshot =
    upstream.downloadRepo(repo, sha, Some(dependency.version), selectPaths(dependency))

  private def selectPaths(dependency: Dependency): Selection = Selection(dependency.files.map(_.src))

  /** None when all files of the dependency are already locked at the latest commit. */
  private def fetchIfChanged(dependency: Dependency, lockfile: Lockfile, mode: UpdateMode): Option[Snapshot] =
    dependency.source match {
      case repo: Repository if mode != UpdateMode.Reset =>
        val sha = upstream.resolveVersion(repo, dependency.version)
        val files = lockfile.files.filter(_.name == dependency.name)
        val origins = files.map(_.base.origin) ++ lockfile.empty.filter(_.name == dependency.name).map(_.origin)
        val current = dependency.isLockedIn(lockfile) && files.forall(_.incoming.isEmpty) && origins.forall(_.resolved.contains(sha))
        Option.when(!current)(fetchRepo(dependency, repo, sha))
      case _ => Some(fetchLatest(dependency))
    }

  private def fetchInParallel[K, V](keys: List[K])(fetch: K => V): Map[K, V] = {
    val pool = Executors.newFixedThreadPool(ParallelDownloads)
    try {
      given ExecutionContext = ExecutionContext.fromExecutor(pool)
      Await.result(Future.traverse(keys.distinct)(k => Future(k -> fetch(k))), Duration.Inf).toMap
    } finally pool.shutdown()
  }

  /** `known` tells entries that lost their files from typos. */
  private def planSteps(dependency: Dependency, snapshot: Snapshot, lockfile: Lockfile, known: Lockfile, now: Instant): List[Step] =
    selectFiles(dependency, snapshot, known).map { (dest, whole, mapping) =>
      val remote = mapping.snippet.extract(whole)
      if (mapping.snippet.isBlock) Block.verifyContent(Snippet.decode(remote.content, whole.path), dependency.name, dest)
      val origin = Origin(dependency.source, dependency.version, snapshot.commit, now)
      val version = LockedVersion(
        origin,
        ProjectPath.parse(whole.path).toTry.get,
        remote.hash,
        mapping.snippet,
        remote.executable && !mapping.snippet.isBlock
      )
      val file = LockedFile(dependency.name, dest, version, None)
      val current = lockfile.files.find(_.target == file.target)
      val latest = file.copy(base = version.copy(origin = keepFetchTime(origin, dependency.name, Some(remote.hash), lockfile)))
      Step(latest, remote, current, adopted = current.isEmpty && dependency.wasEmpty(mapping, known) && readLocal(file).nonEmpty)
    }

  /** The same version keeps its time, so that an update without changes leaves the lockfile as it is. Without commits, `hash` tells. */
  private def keepFetchTime(origin: Origin, name: String, hash: Option[String], lockfile: Lockfile): Origin = {
    val versions = lockfile.files.filter(_.name == name).flatMap(f => f.base :: f.incoming.toList)
    val known = versions.filter(v => origin.resolved.nonEmpty || hash.contains(v.hash)).map(_.origin) ++
      lockfile.empty.filter(e => e.name == name && (origin.resolved.nonEmpty || hash.isEmpty)).map(_.origin)
    known
      .find(o => o.source == origin.source && o.resolved == origin.resolved)
      .getOrElse(origin)
      .copy(version = origin.version)
  }

  private def selectFiles(
      dependency: Dependency,
      snapshot: Snapshot,
      known: Lockfile
  ): List[(os.SubPath, RemoteFile, Mapping)] =
    dependency.files.flatMap { mapping =>
      val files = snapshot.files.filter(f => Selection(List(mapping.src)).includes(f.path))
      // What was installed from here has vanished upstream. What never was is a typo.
      if ((files.isEmpty && !dependency.wasInstalled(mapping, known)) || (snapshot.isFile && mapping.src != os.sub))
        throw NotFoundError(s"${dependency.source}: no file or directory '${mapping.src}'${snapshot.commit.fold("")(c => s" at $c")}")
      if (files.nonEmpty && !mapping.snippet.isEmpty && !snapshot.isFile && !files.exists(_.path == mapping.src.toString))
        throw ForbiddenError(s"${dependency.name}: '${
            if (mapping.src == os.sub) dependency.source else mapping.src
          }' is a directory: range, indent and block need a single file")
      files.map { f =>
        val inside = f.path.stripPrefix(mapping.src.toString).stripPrefix("/")
        val dest = if (snapshot.isFile || inside.isEmpty) mapping.dst.toString else s"${mapping.dst}/$inside"
        (ProjectPath.parseDestination(dest).toTry.get, f, mapping)
      }
    }

  /** Git is the only place where the overwritten version survives, so it must be there. */
  private def verifyCommitted(steps: List[Step], manifest: Manifest, mode: UpdateMode): Unit = {
    val overwritten = for {
      step <- steps
      if !step.isNew && decide(step, manifest.chooseMode(step.latest.name, mode)) == UpdateAction.OverwriteConflict
    } yield step.latest.path
    val unsaved = overwritten.distinct.filterNot(p => Git.isCommitted(root / p))
    if (unsaved.nonEmpty)
      throw ForbiddenError(
        s"would overwrite changes that are not committed to git: ${unsaved.mkString(", ")} (commit them first, or use --keep)"
      )
  }

  /** What keeps a file from being written, before anything is. `deleted` are the files that make room first. A `waiver` is the option that
    * allows to replace other content. Without one, that is already allowed.
    */
  private def findObstacle(step: Step, deleted: List[LockedFile], waiver: Option[String]): Option[String] =
    findBlockedPath(step.latest, deleted).orElse(
      waiver.filter(_ => step.isNew && isOccupied(step) && !isDeleted(root / step.latest.path, deleted)).map { w =>
        s"'${step.latest.path}' already exists with other content ($w)"
      }
    )

  /** A file above the path, or a directory in its place, is never replaced. Empty directories are left over from deleted files. */
  private def findBlockedPath(file: LockedFile, deleted: List[LockedFile]): Option[String] = {
    val path = root / file.path
    val parents = (1 until file.path.segments.size).map(n => root / file.path.segments.take(n))
    def isInTheWay(p: os.Path): Boolean = !os.isDir(p) && !isDeleted(p, deleted)
    parents
      .find(p => os.exists(p) && isInTheWay(p))
      .map(p => s"'${file.path}' cannot be written: '${p.relativeTo(root)}' is a file")
      .orElse(
        Option.when(os.isDir(path) && os.walk(path).exists(isInTheWay))(
          s"'${file.path}' cannot be written: a directory with other files is there"
        )
      )
  }

  private def verifyNoObstacles(obstacles: List[String]): Unit =
    if (obstacles.nonEmpty) throw ForbiddenError(obstacles.mkString(", "))

  /** An untracked file or block with other content is here. An empty pair of markers shows where the user wants the block. */
  private def isOccupied(step: Step): Boolean =
    step.current.isEmpty && readLocal(step.latest).exists(c => toHash(c) != step.remote.hash && !(step.latest.isBlock && c.isEmpty))

  private def isDeleted(path: os.Path, deleted: List[LockedFile]): Boolean =
    deleted.exists(f => !f.isBlock && isSameFile(root / f.path, path))

  /** On a disk that ignores case, a file answers to other names too. */
  private def isSameFile(a: os.Path, b: os.Path): Boolean =
    a == b || (os.exists(a) && os.exists(b) && Files.isSameFile(a.toNIO, b.toNIO))

  private def verifyLockfileCurrent(dependencies: List[Dependency], lockfile: Lockfile): Unit = {
    val changed = dependencies.filterNot(_.isLockedIn(lockfile)).map(_.name)
    val removed = lockfile.files.map(_.name).filterNot(n => dependencies.exists(_.name == n))
    val stale = (changed ++ removed).distinct
    if (stale.nonEmpty) throw ForbiddenError(s"$LockfileName does not match $ManifestName for ${stale.mkString(", ")}: run 'rudy update'")
  }

  private def readClock(): Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

  private def writeUpstream(file: LockedFile, remote: RemoteFile): LockedFile = {
    if (file.isBlock) writeBlock(file, remote.content) else writeFile(root / file.path, remote)
    adoptBase(file, remote)
  }

  /** Makes a version the base of the file on disk, and drops an incoming one. */
  private def adoptBase(file: LockedFile, remote: RemoteFile): LockedFile = {
    writeCached("base", file, remote)
    os.remove(findCached("incoming", file), checkExists = false)
    file
  }

  private def writeBlock(file: LockedFile, content: Array[Byte]): Unit =
    editLocal(file)(Block.write(_, file.name, file.path, Snippet.decode(content, file.path.toString), file.base.snippet))

  private def editLocal(file: LockedFile)(edit: String => String): Unit = {
    val path = root / file.path
    val text = if (os.isFile(path)) Snippet.decode(os.read.bytes(path), file.path.toString) else ""
    val edited = edit(text)
    if (edited != text) writeFile(path, RemoteFile(path.last, edited.getBytes("UTF-8"), executable = false))
  }

  private def restoreLocal(file: LockedFile): Unit = {
    val base = findCached("base", file)
    if (file.isBlock) writeBlock(file, os.read.bytes(base))
    else writeFile(root / file.path, RemoteFile(base.last, os.read.bytes(base), base.toIO.canExecute))
  }

  /** A file with nothing left but the block goes with it. */
  private def deleteLocal(file: LockedFile): Unit =
    if (!file.isBlock) { if (os.isFile(root / file.path)) os.remove(root / file.path) }
    else if (readLocal(file).nonEmpty) {
      editLocal(file)(Block.remove(_, file.name, file.path))
      if (os.read(root / file.path).isBlank) os.remove(root / file.path)
    }

  /** The present content of a file or block. None when it was deleted. */
  private def readLocal(file: LockedFile): Option[Array[Byte]] = {
    val path = root / file.path
    if (!os.isFile(path)) None
    else {
      val content = os.read.bytes(path)
      if (file.isBlock) Block.read(Snippet.decode(content, file.path.toString), file.name, file.path).map(_.getBytes("UTF-8"))
      else Some(content)
    }
  }

  /** `kind` is base, incoming or local. Blocks are kept apart: several may belong to one file. */
  private def findCached(kind: String, file: LockedFile): os.Path =
    if (file.isBlock) cache / "blocks" / file.name / kind / file.path else cache / kind / file.path

  /** As a new file, because an old one would keep its executable bit. */
  private def writeCached(kind: String, file: LockedFile, remote: RemoteFile): Unit = {
    val path = findCached(kind, file)
    if (os.isFile(path)) os.remove(path)
    writeFile(path, remote)
  }

  private def writeFile(path: os.Path, remote: RemoteFile): Unit = {
    // Empty directories are left over from deleted files.
    if (os.isDir(path) && os.walk(path).forall(os.isDir(_))) os.remove.all(path)
    os.write.over(path, remote.content, createFolders = true)
    if (remote.executable) path.toIO.setExecutable(true, false)
  }

  /** Downloads the versions that are missing from the cache. */
  private def restoreCache(wanted: List[(String, LockedFile, LockedVersion)]): Unit = {
    val missing = wanted.filterNot((kind, f, v) => hashFile(findCached(kind, f)).contains(v.hash))
    val needed = missing.map(_._3).groupMap(v => (v.origin.source, v.origin.resolved))(_.upstream)
    val snapshots = fetchInParallel(needed.keys.toList)(key => upstream.download(key._1, key._2, Selection(needed(key))))
    val found = missing.map { (kind, f, v) =>
      val remote = snapshots((v.origin.source, v.origin.resolved)).files
        .find(r => ProjectPath.parse(r.path).contains(v.upstream))
        .map(v.snippet.extract)
        .filter(_.hash == v.hash)
        .getOrElse(throw UpstreamError(s"${f.path}: ${v.origin.source} no longer serves the locked $kind version: run 'rudy update'"))
      (kind, f, remote)
    }
    found.foreach(writeCached)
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

  private def loadLockfile(): Lockfile = Lockfile.parse(readIfExists(lockfilePath)).toTry.get

  private def readIfExists(path: os.Path): String = if (os.exists(path)) os.read(path) else ""

  private def saveLockfile(lockfile: Lockfile): Unit = {
    val temp = cache / LockfileName
    os.write.over(temp, Lockfile.render(lockfile))
    os.move.over(temp, lockfilePath)
  }
}
