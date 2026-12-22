package io.github.ttbox.kodifin.ui.remote

import io.github.ttbox.kodifin.R
import io.github.ttbox.kodifin.model.MediaEntry
import io.github.ttbox.kodifin.model.MediaSection
import io.github.ttbox.kodifin.model.SupportsLibrary
import io.github.ttbox.kodifin.text.UiText
import io.github.ttbox.kodifin.text.text
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** [play] lance un élément jouable (même action que depuis la recherche ou la série). */
class LibraryFeature internal constructor(
    private val session: RemoteSession,
    private val play: (MediaEntry) -> Unit,
) {
    private var job: Job? = null

    /** Gardées ici pour survivre à la rotation et au changement d'onglet. */
    internal val listScroll = LevelScrollMemory()
    internal val gridScroll = LevelScrollMemory()

    /** Une seule fois, à la première ouverture du volet. */
    fun open() {
        val c = session.connectedAs<SupportsLibrary>() ?: return
        val lib = session.value.library
        if (lib.sectionsLoaded || lib.loading) return
        job?.cancel()
        session.update { it.copy(library = it.library.copy(loading = true)) }
        job = session.scope.launch {
            val sections = session.load { c.sections() }
            session.update {
                it.copy(
                    library = it.library.copy(
                        sections = sections ?: it.library.sections,
                        sectionsLoaded = sections != null,
                        loading = false,
                    ),
                )
            }
        }
    }

    fun openSection(section: MediaSection) = pushFolder(section.id, section.text)

    fun openEntry(entry: MediaEntry) {
        if (entry.browsable) pushFolder(entry.id, entry.titleText()) else play(entry)
    }

    private fun pushFolder(id: String, title: UiText) {
        session.connectedAs<SupportsLibrary>() ?: return
        job?.cancel()
        val depth = session.value.library.path.size + 1
        listScroll.forgetFrom(depth)
        gridScroll.forgetFrom(depth)
        session.update {
            it.copy(library = it.library.copy(path = it.library.path + LibraryLevel(id, title), loading = false))
        }
        loadPage()
    }

    fun loadMore() {
        val lib = session.value.library
        val level = lib.current ?: return
        if (lib.loading || level.endReached || level.error != null) return
        loadPage()
    }

    fun retry() {
        val lib = session.value.library
        if (lib.loading || lib.current?.error == null) return
        loadPage()
    }

    private fun loadPage() {
        val c = session.connectedAs<SupportsLibrary>() ?: return
        val lib = session.value.library
        val level = lib.current ?: return
        val depth = lib.path.size
        session.update { it.copy(library = it.library.copy(loading = true)) }
        job = session.scope.launch {
            val page = session.load { c.browse(level.id, level.offset, LIBRARY_PAGE_SIZE) }
            session.update { s ->
                val path = s.library.path
                // Navigation entre-temps (retour) : la page reçue ne concerne plus le dossier affiché.
                if (path.size != depth || path.last().id != level.id) {
                    return@update s.copy(library = s.library.copy(loading = false))
                }
                val updated = if (page == null) {
                    path.last().copy(error = UiText.Res(R.string.remote_folder_failed))
                } else {
                    path.last().withPage(page)
                }
                s.copy(library = s.library.copy(path = path.dropLast(1) + updated, loading = false))
            }
        }
    }

    /** `false` si l'on est déjà à la racine (le retour système s'applique). */
    fun back(): Boolean {
        if (session.value.library.path.isEmpty()) return false
        job?.cancel()
        session.update { it.copy(library = it.library.copy(path = it.library.path.dropLast(1), loading = false)) }
        return true
    }

    internal fun cancel() {
        job?.cancel()
        listScroll.forgetFrom(0)
        gridScroll.forgetFrom(0)
    }
}
