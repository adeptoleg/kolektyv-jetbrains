package dev.kolektyv.phpstorm

import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Path

/** Files of the IDE project named in the feed (relative to the project folder; never outside it). */
object ProjectFiles {
    private fun target(project: Project, relative: String): Path? {
        val base = project.basePath?.let { Path.of(it).normalize() } ?: return null
        val target = try {
            base.resolve(relative).normalize()
        } catch (_: Exception) {
            return null
        }
        return target.takeIf { it.startsWith(base) }
    }

    /** For [PathLinks.find]: true when [relative] is an existing file of the project (root-level file links). */
    fun exists(project: Project, relative: String): Boolean = target(project, relative)?.toFile()?.isFile == true

    /** EDT: opens [relative] at [line]; false when the file is absent (the caller tells the user). */
    fun open(project: Project, relative: String, line: Int?): Boolean {
        val file = target(project, relative)?.let { LocalFileSystem.getInstance().findFileByNioFile(it) }
        if (file == null || file.isDirectory) return false
        OpenFileDescriptor(project, file, maxOf(0, (line ?: 1) - 1), 0).navigate(true)
        return true
    }
}
