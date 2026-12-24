package org.bargsten.rudy

import cats.syntax.all.*
import com.monovore.decline.{Argument, Command, Help, HelpFormat, Opts}

import error.DecodeError

enum CliCommand {
  case Add(
      name: String,
      source: Source,
      paths: List[String],
      dst: Option[String],
      version: Version,
      range: Option[LineRange],
      indent: Option[Long | String],
      block: Boolean,
      comment: Option[String],
      force: Boolean
  )
  case Install
  case Update(names: List[String], mode: UpdateMode)
  case Outdated(names: List[String])
  case Status(json: Boolean)
  case Diff(target: String)
  case Resolve(target: String)
  case Remove(name: String, force: Boolean)
  case Eject(name: String)
  case PrintVersion
}

/** The command line: what can be typed and its help. Nothing here runs a command. */
object Cli {

  /** The Makefile reads it, and a release needs a tag with the same version. */
  val ProgramVersion = "0.1.0"

  /** The Makefile passes the commit, which tells apart builds of the same version, such as release candidates. */
  def renderVersion(commit: Option[String]): String = ProgramVersion + commit.fold("")(c => s" ($c)")

  private given Argument[Source] = toArgument("source")(Source.parse)
  private given Argument[LineRange] = toArgument("range")(LineRange.parseOption)
  private given Argument[Long | String] =
    toArgument("spaces or text")(v => Right(v.toLongOption.getOrElse(v.replace("\\t", "\t"))))

  private val name = Opts.argument[String]("name")
  private val names = Opts.arguments[String]("name").orEmpty
  private val target = Opts.argument[String]("name or file")

  private val version: Opts[Version] = {
    val branch = Opts
      .option[String]("branch", "Follow a branch, by default the repository's default branch.", metavar = "name")
      .mapValidated(v => toValidated(Version.of(Some(v), None, None)))
    val tag = Opts
      .option[String]("tag", "Use a tag.", metavar = "name")
      .mapValidated(v => toValidated(Version.of(None, Some(v), None)))
    val ref = Opts
      .option[String]("ref", "Use a full commit hash or refs/...", metavar = "ref")
      .mapValidated(v => toValidated(Version.of(None, None, Some(v))))
    branch.orElse(tag).orElse(ref).withDefault(Version.Default)
  }

  private val add = Opts.subcommand(
    "add",
    """Install files as a named dependency, or add files to one.
      |
      |<source> is github:<owner>/<repo>, gitlab:<group>/<project>, git+<url>, a URL, or a local path
      |like ../shared. <path> is a file or directory inside the source.""".stripMargin
  ) {
    (
      name,
      Opts.argument[Source](),
      Opts.arguments[String]("path").orEmpty,
      Opts
        .option[String]("dst", "Destination, by default the file name. With a trailing / the directory to put it in.", metavar = "path")
        .orNone,
      version,
      Opts
        .option[LineRange](
          "range",
          "Take only these lines: 10,50 or /start/,/end/ (without the end line) or /start/,/end/+ or /start/,+20."
        )
        .orNone,
      Opts.option[Long | String]("indent", "Replace the shared indentation by this many spaces, or by a text like '\\t'.").orNone,
      Opts.flag("block", "Keep the text as a block between markers, inside a file that is otherwise yours.").orFalse,
      Opts
        .option[String]("comment", "Comment style of the markers, by default chosen by file name: '#' or '<!-- -->'.", metavar = "style")
        .orNone,
      Opts.flag("force", "Overwrite existing files.").orFalse
    ).mapN(CliCommand.Add.apply)
  }

  private val install = Opts.subcommand("install", "Restore missing files exactly as locked in rudy.lock.")(Opts(CliCommand.Install))

  private val update = Opts.subcommand(
    "update",
    """Fetch the latest versions, of all dependencies or of those named. Exits with 1 when there were
      |conflicts or a dependency was skipped.
      |
      |What it does with your changes. A conflict is a file that you and upstream both changed:
      |
      |                            conflict,         conflict,                    other files
      |                            yours committed   yours not committed          you changed
      |  rudy update               overwritten       dependency skipped           stay
      |  rudy update --overwrite   overwritten       overwritten, yours is lost   stay
      |  rudy update --reset       overwritten       overwritten, yours is lost   overwritten
      |  rudy update --keep        stays             stays                        stay
      |
      |After an overwrite, compare with git diff. With on_conflict = "keep" in rudy.toml, a plain update
      |leaves your file alone: see rudy diff and rudy resolve.""".stripMargin
  ) {
    val overwrite = Opts.flag("overwrite", "In a conflict, take the upstream version, even if yours is not committed to git.")
    val reset = Opts.flag("reset", "Set all files back to upstream: give up all local changes and restore deleted files.")
    val keep = Opts.flag("keep", "Never overwrite a file.")
    val mode = overwrite
      .as(UpdateMode.Overwrite)
      .orElse(reset.as(UpdateMode.Reset))
      .orElse(keep.as(UpdateMode.Keep))
      .withDefault(UpdateMode.Safe)
    (names, mode).mapN(CliCommand.Update.apply)
  }

  private val outdated =
    Opts.subcommand("outdated", "Show what update would change, without writing anything. Exits with 1 when something is outdated.")(
      names.map(CliCommand.Outdated.apply)
    )

  private val status = Opts.subcommand("status", "Show the state of each file.")(
    Opts.flag("json", "Print JSON, with the paths of base, local and incoming versions.").orFalse.map(CliCommand.Status.apply)
  )

  private val diff = Opts.subcommand("diff", "Show the changes from base to local and, for a conflict, from base to incoming.")(
    target.map(CliCommand.Diff.apply)
  )

  private val resolve = Opts.subcommand("resolve", "Mark conflicts as resolved: the files on disk now build on the incoming version.")(
    target.map(CliCommand.Resolve.apply)
  )

  private val remove = Opts.subcommand("remove", "Delete a dependency and its files.")(
    (name, Opts.flag("force", "Delete modified files too.").orFalse).mapN(CliCommand.Remove.apply)
  )

  private val eject = Opts.subcommand("eject", "Stop tracking a dependency and keep its files.")(name.map(CliCommand.Eject.apply))

  private val printVersion = Opts.flag("version", "Print the version of rudy.").as(CliCommand.PrintVersion)

  private val rudy = Command("rudy", "Install files from remote sources and track where they came from.")(
    List(add, install, update, outdated, status, diff, resolve, remove, eject, printVersion).reduceLeft(_ orElse _)
  )

  /** Left without errors is a request for help. decline knows `--help` only as the first argument of a command. */
  def parse(args: List[String]): Either[Help, CliCommand] = args match {
    case command :: rest if rest.contains("--help") => readHelp(command)
    case command :: rest                            =>
      val repeated = findRepeated(rest)
      if (repeated.isEmpty) rudy.parse(args)
      else readHelp(command).leftMap(_.withErrors(repeated.map(option => s"$option was given more than once")))
    case Nil => rudy.parse(Nil)
  }

  private def readHelp(command: String): Either[Help, CliCommand] = rudy.parse(List(command, "--help"))

  /** decline would silently take the last one. A lone `--` can be a comment style. */
  private def findRepeated(args: List[String]): List[String] = {
    val options = args.filter(a => a.startsWith("--") && a != "--").map(_.takeWhile(_ != '='))
    options.diff(options.distinct).distinct
  }

  /** Without the options and commands, because the message would scroll away above them. */
  def renderErrors(help: Help): String = {
    val usage = HelpFormat.Plain.withErrors(false).withDescription(false).withOptions(false).withCommands(false)
    (help.errors.map(e => s"rudy: $e") :+ "" :+ help.render(usage)).mkString("\n")
  }

  private def toArgument[A](metavar: String)(parse: String => Either[DecodeError, A]): Argument[A] =
    Argument.from(metavar)(v => toValidated(parse(v)))

  private def toValidated[A](result: Either[DecodeError, A]) = result.leftMap(_.msg).toValidatedNel
}
