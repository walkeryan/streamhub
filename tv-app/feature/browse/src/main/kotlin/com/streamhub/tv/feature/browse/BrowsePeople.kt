package com.streamhub.tv.feature.browse

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner

/**
 * Native browsing as one person has it: the screens they opened and where focus was ([state]), and the
 * view models that hold what was read from the server for them ([store]).
 */
class BrowseSession internal constructor(person: String?) {
    /** Who this is for (server and person); null until someone is known. */
    var person: String? = person
        internal set
    val state = BrowseHostState()
    internal val store = ViewModelStore()
}

/**
 * Whose native browsing is on screen. Each person gets their own [BrowseSession].
 *
 * Before this, the screens and their view models lived as long as the app and were told of a new
 * person only by a refresh count. Screens that were not on show at that moment missed it, so after a
 * switch the menu showed the new person and the page still showed the last person's titles. Now a
 * switch throws the old session away: browsing starts again on Home and every screen reads again.
 */
class BrowsePeople {
    var session by mutableStateOf(BrowseSession(null))
        private set

    /** The screens of whoever is watching now. */
    val state: BrowseHostState get() = session.state

    /**
     * [person] (server and person) is watching now. True when that is someone else than before and
     * browsing started again. Null (signed out, not read yet) changes nothing, and the first person
     * known keeps what is already open (a link the app was started with).
     */
    fun show(person: String?): Boolean {
        val now = session
        if (person == null || person == now.person) return false
        if (now.person == null) { now.person = person; return false }
        session = BrowseSession(person)
        now.store.clear()
        return true
    }

    /** The app is closing: the view models end. */
    fun close() = session.store.clear()
}

/** View models of [store], made the way [parent] makes its own (Hilt's factory in the app). */
private class PersonOwner(private val parent: HasDefaultViewModelProviderFactory, override val viewModelStore: ViewModelStore) :
    ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
    override val defaultViewModelProviderFactory: ViewModelProvider.Factory get() = parent.defaultViewModelProviderFactory
    override val defaultViewModelCreationExtras: CreationExtras get() = parent.defaultViewModelCreationExtras
}

private class PlainOwner(override val viewModelStore: ViewModelStore) : ViewModelStoreOwner

/**
 * Draws [content] for whoever [people] says is watching. When that changes, everything under it is
 * made again: no remembered state, saved scroll position or view model of the person before is used.
 */
@Composable
fun PersonBrowsing(people: BrowsePeople, content: @Composable (BrowseHostState) -> Unit) {
    val session = people.session
    key(session) {
        val parent = LocalViewModelStoreOwner.current
        val owner = remember(parent) { (parent as? HasDefaultViewModelProviderFactory)?.let { PersonOwner(it, session.store) } ?: PlainOwner(session.store) }
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { content(session.state) }
    }
}
