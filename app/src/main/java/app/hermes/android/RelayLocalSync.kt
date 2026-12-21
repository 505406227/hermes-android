package app.hermes.android

import android.content.Context
import kotlinx.coroutines.CancellationException

private class LocalDelivery(
    val context: Context,
    val store: PushRelayStore,
    val offer: RelayOffer,
    val entry: RelayRegistration,
    val relay: PushRelay,
) {
    private val account = offer.account
    private val profile = offer.profile
    private val inbox = ResultInboxStore.get(context, account.storage.key)
    private val generation = inbox.generation

    private fun current() =
        generation == inbox.generation &&
            offer.valid(context) &&
            store.current(entry) &&
            entry.flags.results &&
            relayFlags(context, account).results

    private fun local() = store.local(entry, System.currentTimeMillis() / 1000L)

    private suspend fun discover(): Set<String> {
        val pending =
            local().mapNotNullTo(mutableSetOf()) {
                val source = inbox.localResult(account, profile, it.key)?.source
                source?.owner?.takeIf { source.kind == ResultKind.Group }
            }
        return account.api.nativeGateway.withGroupLookup(profile, offer.auth, { check(current()) }) { read ->
            discoverRelayGroups(
                profile,
                store.resultsSince(entry),
                pending,
                ::current,
                { store.groupCursor(entry, it) },
                { room, through -> store.advanceGroup(entry, room, through) },
                { inbox.discoveredGroupResult(account, entry, it, generation) },
                read,
            )
        }
    }

    suspend fun sync() {
        check(current())
        var retry: Exception? = null
        val rooms =
            try {
                discover()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiException && failure.httpCode == 401) throw failure
                when {
                    failure.groupAccessLost() -> emptySet()
                    failure is NativeGatewayRpcException && failure.code == -32601 -> emptySet()
                    else -> {
                        retry = failure
                        null
                    }
                }
            }
        val queue = local().sortedBy { inbox.localResult(account, profile, it.key)?.occurred }
        for (item in queue) {
            check(current())
            try {
                syncOne(item, rooms)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiException && failure.httpCode == 401 || failure is RelayProblem && failure.status == 403) throw failure
                retry = failure
            }
        }
        retry?.let { throw it }
    }

    private suspend fun syncOne(
        item: RelayLocalResult,
        rooms: Set<String>?,
    ) {
        val result = inbox.localResult(account, profile, item.key)
        val source = result?.source
        val read = item.phase == LocalPhase.Read || result?.unread == false
        if (source?.kind == ResultKind.Group && rooms == null) return
        val allowed =
            when (source?.kind) {
                ResultKind.Group -> source.owner in rooms.orEmpty()
                ResultKind.Native -> {
                    val session = account.api.getSession(source.storedId, profile).getOrThrow()
                    session != null && !session.archived && session.id == source.storedId && isVerifiedDirectSource(session.source)
                }
                // A trimmed local read marker contains only the opaque key.
                null -> item.phase == LocalPhase.Read
                else -> false
            }
        if (!current()) return
        if (!allowed) {
            inbox.withdrawLocal(account, item.key)
            store.transition(entry, item, null)
            return
        }
        val active =
            item.phase == LocalPhase.Publishing &&
                result?.noticeFor(account.reminderOwner)?.let { ResultReminders.active(context, it) } == true
        val action = if (read) LocalAction.Read else item.action(active)
        val receipt = relay.coordinate(item, action)
        if (!current()) return
        when (receipt) {
            LocalReceipt.Read -> {
                inbox.remoteRead(account, item.key)
                inbox.withdrawLocal(account, item.key)
                store.transition(entry, item, null)
            }
            LocalReceipt.Posted -> store.transition(entry, item, LocalPhase.Confirmed)
            LocalReceipt.Other -> store.transition(entry, item, LocalPhase.Other)
            LocalReceipt.Mine -> {
                if (action != LocalAction.Claim || item.phase != LocalPhase.Pending || result == null) return
                if (!inbox.presentLocal(account, entry, item, ::current)) return
                val posting = item.copy(phase = LocalPhase.Publishing)
                if (!store.transition(entry, posting, LocalPhase.Posted)) {
                    inbox.withdrawLocal(account, item.key)
                    return
                }
                val posted = item.copy(phase = LocalPhase.Posted)
                if (relay.coordinate(posted, LocalAction.Posted) == LocalReceipt.Read) {
                    if (!current()) return
                    inbox.remoteRead(account, item.key)
                    inbox.withdrawLocal(account, item.key)
                    store.transition(entry, posted, null)
                } else {
                    store.transition(entry, posted, LocalPhase.Confirmed)
                }
            }
        }
    }
}

internal suspend fun syncLocalResults(
    context: Context,
    store: PushRelayStore,
    offer: RelayOffer,
    entry: RelayRegistration,
    relay: PushRelay,
) {
    if (entry.flags.results) LocalDelivery(context, store, offer, entry, relay).sync()
}
