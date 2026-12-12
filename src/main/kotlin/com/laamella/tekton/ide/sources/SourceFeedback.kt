package com.laamella.tekton.ide.sources

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiManager
import com.intellij.util.concurrency.AppExecutorUtil
import com.laamella.tekton.ide.TektonModel
import com.laamella.tekton.model.Ref
import com.laamella.tekton.model.TektonResource
import com.laamella.tekton.model.Unresolved
import java.util.concurrent.ConcurrentHashMap

/** Balloons about fetching and scanning task sources (design §6.3). */
object SourceNotifications {
    const val GROUP = "Tekton"

    /** Shows a balloon; [lines] become the body, one per line. */
    fun notify(project: Project, type: NotificationType, title: String, lines: List<String>, settingsLink: Boolean = false): Notification {
        val body = lines.joinToString("<br>") { StringUtil.escapeXmlEntities(it) }
        val n = NotificationGroupManager.getInstance().getNotificationGroup(GROUP).createNotification(title, body, type)
        if (settingsLink) n.addAction(NotificationAction.createSimple("Task sources…") {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, SourcesConfigurable::class.java)
        })
        n.notify(project)
        return n
    }
}

/**
 * Follows the refs that "Add Tekton task source…" was used on, and says once per ref what came of
 * it: resolved, still not found, or why not. Re-checked whenever the sources changed something
 * ([TektonSourcesListener]); a ref that is still being fetched or scanned waits for the next change.
 */
@Service(Service.Level.PROJECT)
class SourceFeedback(private val project: Project) : Disposable {
    private data class Followed(val ref: Ref, val wantPipeline: Boolean, val fileUrl: String?)
    private val followed = ConcurrentHashMap.newKeySet<Followed>()

    init {
        project.messageBus.connect(this).subscribe(TektonSourcesListener.TOPIC, TektonSourcesListener { check() })
    }

    /** Reports on [ref] (used in [file]) once it has resolved, or failed to. */
    fun follow(ref: Ref, wantPipeline: Boolean, file: VirtualFile?) {
        followed += Followed(ref, wantPipeline, file?.url)
        check()
    }

    private data class Outcome(val resource: TektonResource?, val why: Unresolved?)

    private fun check() {
        if (followed.isEmpty()) return
        ReadAction.nonBlocking<List<Pair<Followed, Outcome>>> {
            followed.map { f ->
                val psi = f.fileUrl?.let { VirtualFileManager.getInstance().findFileByUrl(it) }?.let { PsiManager.getInstance(project).findFile(it) }
                // One lookup: a scan finishing between resolve() and whyNot() would read as "not found".
                val l = TektonModel.lookup(project, psi)(f.ref, f.wantPipeline)
                f to Outcome(l.resource, if (l.resource == null) l.why else null)
            }
        }.inSmartMode(project).expireWith(this)
            .finishOnUiThread(ModalityState.nonModal()) { results ->
                for ((f, o) in results) {
                    if (o.why == Unresolved.Pending || !followed.remove(f)) continue
                    report(f, o)
                }
            }.submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun report(f: Followed, o: Outcome) {
        val what = f.ref.display()
        val r = o.resource
        if (r != null) {
            val where = VirtualFileManager.getInstance().findFileByUrl(r.source.file)?.presentableUrl ?: r.source.file
            SourceNotifications.notify(project, NotificationType.INFORMATION, "Resolved $what", listOf("${r.kind} ${r.name} in $where"))
                .addAction(NotificationAction.createSimpleExpiring("Go to ${r.kind}") { TektonModel.navigate(project, r.source) })
            return
        }
        val why = when (val w = o.why) {
            is Unresolved.Failed -> w.message
            Unresolved.NoSource -> "No task source serves this ref: the new source does not match its location"
            Unresolved.Ignored -> "An ignore pattern matches this ref"
            else -> "Not found in the project or the task sources"
        }
        SourceNotifications.notify(project, NotificationType.WARNING, "Still cannot resolve $what", listOf(why), settingsLink = true)
    }

    override fun dispose() {}

    companion object {
        fun getInstance(project: Project): SourceFeedback = project.service()
    }
}
