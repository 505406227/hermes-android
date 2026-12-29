package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Batch1076ShareIntentIsolationTest {
    @Test
    fun repeatedRecreatesUnderAccountBPreserveAccountAAndNeverFabricateNewShare() {
        var seq = 0
        val nextId = { "share-${++seq}" }

        // 1. Account A receives a fresh ACTION_SEND share intent.
        val initial =
            resolveSharedIntentDelivery(
                isSendAction = true,
                launchedFromHistory = false,
                restoring = false,
                restoredId = null,
                restoredRecipient = null,
                currentRecipient = "acct-A",
                newDeliveryId = nextId,
            )
        assertEquals(SharedIntentDeliveryState("share-1", "acct-A"), initial.nextState)
        assertEquals("share-1", initial.ingestDeliveryId)

        // 2. Switch to account B and recreate Activity 3 times in a row.
        var saved = initial.nextState
        repeat(3) {
            val recreated =
                resolveSharedIntentDelivery(
                    isSendAction = true,
                    launchedFromHistory = false,
                    restoring = true,
                    restoredId = saved.deliveryId,
                    restoredRecipient = saved.recipient,
                    currentRecipient = "acct-B",
                    newDeliveryId = nextId,
                )
            assertEquals(SharedIntentDeliveryState("share-1", "acct-A"), recreated.nextState)
            assertNull(recreated.ingestDeliveryId)
            saved = recreated.nextState
        }
        assertEquals(1, seq)

        // 3. Restoring back to account A accepts the original id without minting a second one.
        val backToA =
            resolveSharedIntentDelivery(
                isSendAction = true,
                launchedFromHistory = false,
                restoring = true,
                restoredId = saved.deliveryId,
                restoredRecipient = saved.recipient,
                currentRecipient = "acct-A",
                newDeliveryId = nextId,
            )
        assertEquals("share-1", backToA.ingestDeliveryId)
        assertEquals(1, seq)
    }

    @Test
    fun restoreWithMissingIdRejectsAndFreshOnNewIntentDeliversToCurrentAccount() {
        var seq = 0
        val nextId = { "share-${++seq}" }

        val missingIdRestore =
            resolveSharedIntentDelivery(
                isSendAction = true,
                launchedFromHistory = false,
                restoring = true,
                restoredId = null,
                restoredRecipient = "acct-A",
                currentRecipient = "acct-B",
                newDeliveryId = nextId,
            )
        assertNull(missingIdRestore.ingestDeliveryId)
        assertEquals(0, seq)

        val historyLaunch =
            resolveSharedIntentDelivery(
                isSendAction = true,
                launchedFromHistory = true,
                restoring = false,
                restoredId = null,
                restoredRecipient = null,
                currentRecipient = "acct-B",
                newDeliveryId = nextId,
            )
        assertNull(historyLaunch.ingestDeliveryId)
        assertEquals(0, seq)

        val newIntent =
            resolveSharedIntentDelivery(
                isSendAction = true,
                launchedFromHistory = false,
                restoring = false,
                restoredId = null,
                restoredRecipient = null,
                currentRecipient = "acct-B",
                newDeliveryId = nextId,
            )
        assertEquals(SharedIntentDeliveryState("share-1", "acct-B"), newIntent.nextState)
        assertEquals("share-1", newIntent.ingestDeliveryId)
    }

    @Test
    fun nonSendActionClearsDeliveryState() {
        val cleared =
            resolveSharedIntentDelivery(
                isSendAction = false,
                launchedFromHistory = false,
                restoring = true,
                restoredId = "share-1",
                restoredRecipient = "acct-A",
                currentRecipient = "acct-A",
            )
        assertEquals(SharedIntentDeliveryState(null, null), cleared.nextState)
        assertNull(cleared.ingestDeliveryId)
    }
}
