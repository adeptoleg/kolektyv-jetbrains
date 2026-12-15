package dev.kolektyv.phpstorm

import com.google.gson.Gson
import com.intellij.codeInsight.daemon.HighlightDisplayKey
import com.intellij.codeInspection.InspectionManager
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemDescriptorUtil
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.profile.codeInspection.InspectionProfileManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.impl.source.PsiFileImpl
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.Processor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Callable

/** A file of a change: [before] is empty for a new file. */
data class ChangedFile(val path: String, val before: String, val after: String)

data class IdeProblem(val file: String, val line: Int, val severity: String, val inspection: String, val message: String, val code: String)

/** [skipped]: files that were not inspected, with the reason; [partial] — why the answer can miss problems. */
data class InspectResult(val problems: List<IdeProblem>, val inspected: Int, val skipped: Map<String, String>, val partial: String? = null)

data class Usage(val file: String, val line: Int, val code: String)

data class UsagesResult(val declared: List<Usage>, val usages: List<Usage>, val more: Boolean, val error: String? = null)

/** Pure rules: which problems of the new text count. */
object ChangeRules {
    const val MAX_FILES = 40
    const val MAX_CHARS = 400_000
    const val MAX_PROBLEMS = 80
    const val MAX_USAGES = 200
    const val NO_VENDOR = "the packages of the project are not installed in the IDE's copy: names the IDE does not know are not reported"
    const val INDEXING = "the IDE is indexing the project"

    private val DECLARED = Regex("""(?:\b(?:function|class|interface|trait|enum|case|const|def|fun|val|var|let)\s+&?|\b(?:public|protected|private|readonly|static|var)\s+(?:[\w\\|?&]++\s++){0,6}+\$)([A-Za-z_\x80-￿][\w\x80-￿]*)""")
    private val TYPED_CONST = Regex("""\bconst\s+[\w\\|?]+\s+([A-Za-z_]\w*)\s*=""")

    /** Names the change declares: the index of the IDE does not know them, so «undefined» about them says nothing. */
    fun declared(texts: List<String>): Set<String> = texts.flatMapTo(HashSet()) { t ->
        (DECLARED.findAll(t) + TYPED_CONST.findAll(t)).map { it.groupValues[1].lowercase() }
    }

    /** About a name of another file. A variable lives in its own function: «undefined variable» always counts. */
    fun unknownName(inspection: String): Boolean =
        (inspection.contains("Undefined") || inspection.contains("Unresolved")) && !inspection.contains("Variable")

    /**
     * The problems of [after] that [before] did not have: the same inspection with the same message on the same code
     * counts once for each time it was there, wherever its line moved to.
     */
    fun added(before: List<IdeProblem>, after: List<IdeProblem>): List<IdeProblem> {
        fun key(p: IdeProblem) = Triple(p.inspection, p.message, p.code)
        val left = before.groupingBy(::key).eachCount().toMutableMap()
        return after.filter { p ->
            val n = left[key(p)] ?: 0
            if (n > 0) left[key(p)] = n - 1
            n == 0
        }
    }

    /** The files within the limits; the others go to [skipped] with the reason. */
    fun accepted(files: List<ChangedFile>, skipped: MutableMap<String, String>): List<ChangedFile> = files.filterIndexed { i, f ->
        val why = when {
            i >= MAX_FILES -> "more than $MAX_FILES files"
            !inside(f.path) -> "not a path inside the project"
            f.after.length > MAX_CHARS || f.before.length > MAX_CHARS -> "too large"
            else -> null
        }
        if (why != null) skipped[f.path] = why
        why == null
    }

    /** A path inside the project: relative, no «..». */
    fun inside(path: String): Boolean =
        path.isNotBlank() && !path.startsWith("/") && !path.contains('\\') && path.split('/').none { it == ".." || it == "." || it.isEmpty() }

    /**
     * A working copy that the Collective made (before 2026-12-15 each task opened one in the IDE): exactly
     * `…/collective/worktrees/<task>/_task`, `…/<task>/_docs` or `…/<task>/<node>`, the ids are ULIDs. A project of the
     * user in a folder with a similar name is not one.
     */
    fun taskFolder(path: String): Boolean = TASK_FOLDER.containsMatchIn(path.replace('\\', '/'))

    private const val ULID = "[0-7][0-9a-hjkmnp-tv-z]{25}"
    private val TASK_FOLDER = Regex("/collective/worktrees/$ULID/(?:_task|_docs|$ULID)/?$")
}

/** Reads the open project only: the changed texts live in memory, so no folder of a task opens as a project. */
object IdeTools {
    private val log = logger<IdeTools>()
    private val gson = Gson()

    fun json(value: Any): String = gson.toJson(value)

    suspend fun inspect(project: Project, files: List<ChangedFile>): InspectResult {
        if (DumbService.isDumb(project)) return InspectResult(emptyList(), 0, emptyMap(), ChangeRules.INDEXING)
        val skipped = linkedMapOf<String, String>()
        val accepted = ChangeRules.accepted(files, skipped)
        // only the accepted texts: a model wrote them, so no work on a text over the limits
        val declared = ChangeRules.declared(accepted.map { it.after })
        val out = mutableListOf<IdeProblem>()
        val failed = sortedSetOf<String>()
        var inspected = 0
        var noVendor = false
        for (f in accepted) {
            val after = problems(project, f.path, f.after, failed)
            if (after == null) {
                skipped[f.path] = "the IDE has no inspections for this file"
                continue
            }
            val before = if (f.before.isEmpty()) null else problems(project, f.path, f.before, failed).orEmpty()
            // only the inspections that worked on both texts: without the old text each old problem looks new
            val ran = if (before == null) after.keys else after.keys intersect before.keys
            if (ran.isEmpty()) {
                skipped[f.path] = "no enabled inspection ran on this file"
                continue
            }
            val now = ran.flatMap { after.getValue(it) }.sortedBy { it.first.line }
            val was = before?.let { b -> ran.flatMap { b.getValue(it) } }.orEmpty()
            val vendor = readAction { hasPackages(project, f.path) }
            if (!vendor) noVendor = true
            inspected++
            out += ChangeRules.added(was.map { it.first }, now.map { it.first }).filterNot { p ->
                val name = now.first { it.first === p }.second
                ChangeRules.unknownName(p.inspection) && (!vendor || name.lowercase() in declared)
            }
        }
        val partial = listOfNotNull(
            ChangeRules.NO_VENDOR.takeIf { noVendor },
            "these inspections failed: ${failed.joinToString()}".takeIf { failed.isNotEmpty() },
            "only the first ${ChangeRules.MAX_PROBLEMS} of ${out.size} problems".takeIf { out.size > ChangeRules.MAX_PROBLEMS },
        ).joinToString("; ").ifEmpty { null }
        return InspectResult(out.take(ChangeRules.MAX_PROBLEMS), inspected, skipped, partial)
    }

    /**
     * The problems of [text] as the file [path] (each with the name it is about), by the inspection that ran: one that
     * failed is not there (it goes to [failed]); null — no language for the file.
     */
    private suspend fun problems(project: Project, path: String, text: String, failed: MutableSet<String>): Map<String, List<Pair<IdeProblem, String>>>? {
        val clean = StringUtil.convertLineSeparators(text)
        val psi = readAction { memoryFile(project, path, clean) } ?: return null
        val profile = InspectionProfileManager.getInstance(project).currentProfile
        val tools = readAction {
            profile.getInspectionTools(psi).filter { w ->
                val key = HighlightDisplayKey.find(w.shortName)
                key != null && w.tool is LocalInspectionTool && profile.isToolEnabled(key, psi) &&
                    (w.language == null || w.language == psi.language.id) &&
                    profile.getErrorLevel(key, psi).severity >= HighlightSeverity.WARNING
            }
        }
        val manager = InspectionManager.getInstance(project)
        val lines = clean.split('\n')
        // the inspections want a progress indicator; a write (typing in the IDE) cancels the read, then it starts again
        val out = linkedMapOf<String, List<Pair<IdeProblem, String>>>()
        for (w in tools) {
            val found = reading {
                val tool = w.tool as LocalInspectionTool
                val found = try {
                    tool.processFile(psi, manager)
                } catch (e: ProcessCanceledException) {
                    throw e
                } catch (e: Exception) {
                    log.info("inspection ${w.shortName} failed on a text in memory", e)
                    null
                } ?: return@reading null
                val severity = profile.getErrorLevel(HighlightDisplayKey.find(w.shortName)!!, psi).severity.name
                found.filterNot { d -> d.psiElement?.let { tool.isSuppressedFor(it) } ?: true }.map { d ->
                    val el = d.psiElement
                    val about = d.textRangeInElement?.takeIf { it.endOffset <= el.textLength }?.substring(el.text) ?: el.text
                    IdeProblem(
                        path, d.lineNumber + 1, severity, w.shortName,
                        StringUtil.removeHtmlTags(ProblemDescriptorUtil.renderDescriptionMessage(d, el)).trim(),
                        lines.getOrElse(d.lineNumber) { "" }.trim().take(200),
                    ) to about.trim().trimStart('$').substringAfterLast('\\')
                }
            }
            if (found == null) failed += w.shortName else out[w.shortName] = found
        }
        return out
    }

    private suspend fun <T> reading(block: () -> T): T = withContext(Dispatchers.IO) {
        ReadAction.nonBlocking(Callable { block() }).wrapProgress(EmptyProgressIndicator()).executeSynchronously()
    }

    private fun memoryFile(project: Project, path: String, text: String): PsiFile? {
        val name = path.substringAfterLast('/')
        val language = (FileTypeManager.getInstance().getFileTypeByFileName(name) as? LanguageFileType)?.language ?: return null
        // «event system enabled» makes it a physical file: an inspection refuses to report on any other
        val psi = PsiFileFactory.getInstance(project).createFileFromText(name, language, text, true, true) ?: return null
        // the real file of the same path: its classes are «the same» classes, not duplicates
        find(project, path)?.let { PsiManager.getInstance(project).findFile(it) }?.let { (psi as? PsiFileImpl)?.originalFile = it }
        return psi
    }

    private fun find(project: Project, path: String): VirtualFile? {
        if (!ChangeRules.inside(path)) return null
        val base = project.guessProjectDir() ?: return null
        val file = base.findFileByRelativePath(path) ?: return null
        return file.takeIf { !it.isDirectory && ProjectFileIndex.getInstance(project).isInContent(it) }
    }

    /** Composer packages of the nearest composer.json above [path] are installed (no composer.json — nothing to miss). */
    private fun hasPackages(project: Project, path: String): Boolean {
        val base = project.guessProjectDir() ?: return true
        var dir = path.substringBeforeLast('/', "")
        while (true) {
            val d = if (dir.isEmpty()) base else base.findFileByRelativePath(dir)
            if (d?.findChild("composer.json") != null) return d.findFileByRelativePath("vendor/autoload.php") != null
            if (dir.isEmpty()) return true
            dir = dir.substringBeforeLast('/', "")
        }
    }

    suspend fun usages(project: Project, path: String, name: String, line: Int): UsagesResult {
        fun none(why: String) = UsagesResult(emptyList(), emptyList(), false, why)
        if (DumbService.isDumb(project)) return none(ChangeRules.INDEXING)
        return readAction {
            val base = project.guessProjectDir() ?: return@readAction none("the project has no folder")
            val file = find(project, path) ?: return@readAction none("no such file in the project that is open in the IDE")
            val psi = PsiManager.getInstance(project).findFile(file) ?: return@readAction none("the IDE can not read this file")
            val wanted = name.trim().trimStart('$')
            val same = PsiTreeUtil.findChildrenOfType(psi, PsiNameIdentifierOwner::class.java)
                .filter { it.nameIdentifier != null && it.name?.trimStart('$').equals(wanted, ignoreCase = true) }
            val targets = same.filter { line <= 0 || lineOf(psi, it.nameIdentifier!!.textOffset) == line }
            if (targets.isEmpty()) {
                return@readAction none("the file does not declare «$wanted»" + if (same.isEmpty()) "" else " on line $line")
            }
            val found = linkedSetOf<Usage>()
            var more = false
            for (t in targets) {
                ReferencesSearch.search(t, GlobalSearchScope.projectScope(project)).forEach(Processor { ref ->
                    val el = ref.element
                    val f = el.containingFile?.virtualFile ?: return@Processor true
                    val rel = VfsUtilCore.getRelativePath(f, base) ?: return@Processor true
                    if (found.size >= ChangeRules.MAX_USAGES) {
                        more = true
                        return@Processor false
                    }
                    found += usage(el.containingFile, rel, el.textRange.startOffset + ref.rangeInElement.startOffset)
                    true
                })
            }
            UsagesResult(
                targets.map { usage(psi, path, it.nameIdentifier!!.textOffset) },
                found.sortedWith(compareBy({ it.file }, { it.line })), more,
            )
        }
    }

    private fun lineOf(file: PsiFile, offset: Int): Int = StringUtil.offsetToLineNumber(file.text, offset) + 1

    private fun usage(file: PsiFile, path: String, offset: Int): Usage {
        val line = lineOf(file, offset)
        return Usage(path, line, file.text.lineSequence().elementAtOrElse(line - 1) { "" }.trim().take(200))
    }
}
