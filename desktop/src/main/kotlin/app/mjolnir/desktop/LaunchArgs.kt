package app.mjolnir.desktop

/** Added to the sign-in launch command, so Mjolnir starts in the tray there but opens its window from the Start menu. */
const val BACKGROUND_FLAG = "--background"

data class LaunchArgs(val background: Boolean, val paths: List<String>)

/** Starts an argument that holds shared text rather than a path; written by the share helper (MjolnirShare.cpp). */
const val SHARED_TEXT_PREFIX = "--shared-text="

/** What a launch hands over: files and folders, and text with the shared links (null: none). */
data class LaunchItems(val files: List<java.io.File>, val text: String?)

/** Sorts the arguments of a launch ([LaunchArgs.paths], maybe from another process) into files and shared links or text. */
fun launchItems(args: List<String>): LaunchItems {
    val (shared, paths) = args.partition(::isShared)
    return LaunchItems(paths.map { java.io.File(it) }, shared.joinToString("\n") { it.removePrefix(SHARED_TEXT_PREFIX) }.ifBlank { null })
}

/** Web links and [SHARED_TEXT_PREFIX] text; anything else is a path. */
private fun isShared(arg: String) =
    arg.startsWith(SHARED_TEXT_PREFIX) || arg.startsWith("https://", ignoreCase = true) || arg.startsWith("http://", ignoreCase = true)

/** Splits the command line into the [BACKGROUND_FLAG] and what to send: paths (made absolute) and shared links or text, sorted by
 * [launchItems]. Blanks are dropped. */
fun parseLaunchArgs(args: Array<String>): LaunchArgs = LaunchArgs(
    background = BACKGROUND_FLAG in args,
    paths = args.filter { it.isNotBlank() && it != BACKGROUND_FLAG }.map { if (isShared(it)) it else java.io.File(it).absolutePath },
)

/** A cold start shows the main window unless it was a background (sign-in) start; no relay yet always shows it (Settings). */
fun showWindowAtStart(background: Boolean, needsRelay: Boolean): Boolean = needsRelay || !background
