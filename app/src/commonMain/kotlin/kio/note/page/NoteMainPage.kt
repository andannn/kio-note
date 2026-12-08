package kio.note.page

import kio.http.appendCookie
import kio.http.requestCookies
import kio.note.sessionCookie
import kio.http.CallContext
import kio.http.currentLogger
import kio.http.info
import kio.http.respondHtml
import kio.note.components.noteAsideMenu
import kio.note.components.noteContent
import kio.note.components.noteMainContentEmpty
import kio.note.util.Config
import kio.note.util.hxGet
import kio.note.util.hxPushUrl
import kio.note.util.hxSwap
import kio.note.util.hxTarget
import kio.note.util.hxTrigger
import kotlinx.coroutines.delay
import kotlinx.html.*
import kotlinx.html.head
import kotlinx.html.link
import kotlinx.html.script
import kotlinx.html.title
import kotlin.math.sign
import kotlin.time.Duration.Companion.seconds

fun TagConsumer<*>.kNoteHead(title: String) {
    head {
        meta(charset = "utf-8")
        meta(name = "viewport", content = "width=device-width, initial-scale=1.0")
        script(src = Config.HTMX_MIN_JS) { }
        script(src = Config.APP_JS) { }
        script(src = Config.HIGHLIGHT_JS) { }
        link(rel = "stylesheet", href = Config.APP_CSS)
        link(rel = "stylesheet", href = Config.HIGHLIGHT_CSS)
        title { +title }
    }
}

suspend fun CallContext.noteMainPage(noteId: Long? = null) {
    currentLogger().info("respond Main Page: noteId=$noteId")
    val sessionId = checkNotNull(requestCookies()["session"])
    respondHtml(configHeaders = {
        appendCookie(sessionCookie(sessionId))
    }) {
        kNoteHead("Knote")

        body(classes = "app") {
            aside (classes = "sidebar") {
                noteAsideMenu(noteId)
            }

            main(classes = "note-editor") {
                id = "note-content"

                if (noteId == null) {
                    noteMainContentEmpty()
                } else {
                    div {
                        hxGet = "/notes/${noteId}/editor"
                        hxTarget = "#note-content"
                        hxTrigger = "load"
                        hxSwap = "innerHTML"
                    }
                }
            }
        }
    }
}
