package net.minipod.android.presentation.mp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minipod.android.core.nostr.FriendList
import net.minipod.android.presentation.components.LocalToastStore
import net.minipod.android.presentation.components.ToastType

// The people who hear the clips you send to Friends: who's on the list, invite someone new, or
// pick from people you already follow. Opened from New clip and from Profile. Mirrors iOS
// MPFriendsView.swift.

@Composable
fun MPFriendsPage(list: FriendList, store: PrivateChatStore, follows: Set<String>, blocked: Set<String>, inviteText: String, onDone: () -> Unit) {
    val palette = LocalMPPalette.current
    val toasts = LocalToastStore.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var picking by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<String?>(null) }
    val friends = list.friends
    LaunchedEffect(friends) { store.loadProfiles(friends) }

    MPSheetPage(if (friends.isEmpty()) "Friends" else "Friends · ${friends.size}", trailing = "Done", onTrailing = onDone) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Only they hear the clips you send to Friends. Nobody is told when you add or remove them.", fontSize = 15.5.sp, color = palette.secondaryText)
            MPPrimaryButton("Add friends", icon = Icons.Outlined.Add, signal = true) { picking = true }
            MPGlassButton("Invite someone new", Modifier.fillMaxWidth(), Icons.Outlined.Share, 50.dp, 16, FontWeight.SemiBold) { mpShare(context, inviteText) }
            if (friends.isNotEmpty()) {
                Column(Modifier.mpPanel().padding(start = 14.dp, end = 4.dp)) {
                    friends.forEachIndexed { i, person ->
                        if (i > 0) MPDivider()
                        val name = store.name(person)
                        Row(Modifier.fillMaxWidth().heightIn(min = 62.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
                            MPAvatar(name, store.avatar(person), size = 40.dp)
                            PersonText(store, person, name, if (person in blocked) "Blocked. Hears nothing from you" else null, Modifier.weight(1f))
                            Box(
                                Modifier.size(44.dp).mpTap(enabled = !list.isSaving, label = "Remove $name") {
                                    removing = person
                                    scope.launch {
                                        try {
                                            list.remove(person)
                                            toasts.show("$name removed", ToastType.Info)
                                        } catch (e: CancellationException) { throw e } catch (e: Exception) {
                                            toasts.show(e.message ?: "Couldn't save your friends.", ToastType.Error)
                                        } finally { removing = null }
                                    }
                                },
                                contentAlignment = Alignment.Center
                            ) {
                                if (removing == person) CircularProgressIndicator(Modifier.size(16.dp), color = palette.text, strokeWidth = 2.dp)
                                else Icon(Icons.Outlined.Close, null, tint = palette.secondaryText, modifier = Modifier.size(17.dp))
                            }
                        }
                    }
                }
                Text("If you remove someone, they get no new clips. Clips they already have stay with them.", fontSize = 14.sp, color = palette.secondaryText)
            }
        }
    }
    MPSheet(true.takeIf { picking }, { picking = false }) { FriendPicker(list, store, follows, blocked) { picking = false } }
}

@Composable
private fun PersonText(store: PrivateChatStore, person: String, name: String, note: String?, modifier: Modifier) {
    val palette = LocalMPPalette.current
    Column(modifier) {
        Text(name, fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold, color = palette.hiText, maxLines = 1, overflow = TextOverflow.Ellipsis)
        (note ?: store.profiles[person]?.username?.takeIf { it.isNotBlank() && it != name }?.let { "@$it" })?.let {
            Text(it, fontSize = 13.5.sp, color = palette.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Tick people to add: the ones you follow or chat with first, or anyone by name or address. */
@Composable
private fun FriendPicker(list: FriendList, store: PrivateChatStore, follows: Set<String>, blocked: Set<String>, onDone: () -> Unit) {
    val palette = LocalMPPalette.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var found by remember { mutableStateOf(listOf<String>()) }
    var picked by remember { mutableStateOf(listOf<String>()) }
    var problem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { store.loadProfiles(follows.take(300)) }
    LaunchedEffect(query) {
        found = emptyList()
        if (query.trim().length < 2) return@LaunchedEffect
        delay(400)
        found = store.searchPeople(query)
    }
    val known = follows + store.chats(follows, blocked).map { it.peer } + picked - blocked - store.myPubkey - list.friends.toSet()
    val named = known.sortedBy { store.name(it).lowercase() }
    val q = query.trim().lowercase()
    val mine = if (q.isEmpty()) named else named.filter { store.name(it).lowercase().contains(q) || store.profiles[it]?.username?.lowercase()?.contains(q) == true }
    val people = mine + found.filter { it !in mine && it !in blocked && it !in list.friends && it != store.myPubkey }

    MPSheetPage("Add friends", leading = "Cancel", onLeading = onDone) {
        Column(Modifier.fillMaxSize()) {
            MPTextField(query, { query = it }, "Name, or paste a Nostr address", Modifier.padding(16.dp),
                leading = { Icon(Icons.Outlined.Search, null, tint = palette.secondaryText, modifier = Modifier.size(18.dp)) })
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 20.dp)) {
                if (people.isEmpty()) item("none") {
                    Text(if (q.isEmpty()) "Search a name, or go back and invite someone new." else "Nobody found yet.",
                        fontSize = 15.sp, color = palette.secondaryText, modifier = Modifier.padding(horizontal = 16.dp))
                }
                items(people, key = { it }) { person ->
                    val name = store.name(person)
                    val on = person in picked
                    Row(
                        Modifier.fillMaxWidth().semantics { selected = on }.mpTap(label = name) {
                            problem = null
                            when {
                                on -> picked = picked - person
                                list.friends.size + picked.size < FriendList.LIMIT -> picked = picked + person
                                else -> problem = FriendList.FULL
                            }
                        }.padding(horizontal = 16.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)
                    ) {
                        MPAvatar(name, store.avatar(person), size = 40.dp)
                        PersonText(store, person, name, null, Modifier.weight(1f))
                        Icon(if (on) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null,
                            tint = if (on) palette.signal else palette.secondaryText, modifier = Modifier.size(24.dp))
                    }
                }
            }
            problem?.let {
                Text(it, fontSize = 14.sp, color = palette.destructive, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp))
            }
            MPPrimaryButton(
                if (picked.isEmpty()) "Pick people to add" else "Add ${picked.size}", Modifier.navigationBarsPadding().padding(16.dp),
                enabled = picked.isNotEmpty(), busy = list.isSaving, signal = true
            ) {
                scope.launch {
                    try { list.add(picked); onDone() } catch (e: CancellationException) { throw e } catch (e: Exception) { problem = e.message }
                }
            }
        }
    }
}
