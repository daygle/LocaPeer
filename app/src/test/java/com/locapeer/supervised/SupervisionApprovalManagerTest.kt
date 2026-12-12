package com.locapeer.supervised

import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.nostr.NostrEvent
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.settings.AppPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.stubbing.Answer
import java.util.concurrent.atomic.AtomicInteger

class SupervisionApprovalManagerTest {
    private val supervised = "c".repeat(64)

    /** The persisted answer queue, as the manager sees it through [AppPreferences].
     *  `@Volatile`: the manager writes from its own dispatcher and the test polls here. */
    private class Store(@Volatile var json: String? = null)

    private fun prefs(store: Store): AppPreferences = mock(AppPreferences::class.java, Answer { invocation ->
        when (invocation.method.name) {
            "getPendingSupervisionAnswersJson" -> store.json
            "setPendingSupervisionAnswersJson" -> {
                store.json = invocation.arguments[0] as String?
                Unit
            }
            else -> Mockito.RETURNS_DEFAULTS.answer(invocation)
        }
    })

    private fun keyManager(): KeyManager = mock(KeyManager::class.java, Answer { invocation ->
        if (invocation.method.name == "ensureKeypair") "00" to "11"
        else Mockito.RETURNS_DEFAULTS.answer(invocation)
    })

    private fun crypto(): CryptoUtils = mock(CryptoUtils::class.java, Answer { invocation ->
        when (invocation.method.name) {
            "hexToBytes", "sha256", "schnorrSign" -> byteArrayOf(0)
            "nip44Encrypt" -> "encrypted"
            "bytesToHex" -> "event"
            else -> Mockito.RETURNS_DEFAULTS.answer(invocation)
        }
    })

    private fun configDao(steps: MutableList<String>? = null): PeerSharingConfigDao =
        mock(PeerSharingConfigDao::class.java, Answer { invocation ->
            if (steps != null && invocation.method.name == "clearSupervision") steps.add("clear")
            Mockito.RETURNS_DEFAULTS.answer(invocation)
        })

    private fun connected() = MutableStateFlow(mapOf("wss://relay.example" to true))

    private fun relay(
        status: MutableStateFlow<Map<String, Boolean>> = connected(),
        publishError: Exception? = null,
        onPublish: (NostrEvent) -> Unit = {},
    ): NostrRelayClient = mock(NostrRelayClient::class.java, Answer { invocation ->
        when (invocation.method.name) {
            "relayStatus", "getRelayStatus" -> status
            "publishEvent" -> {
                onPublish(invocation.arguments[0] as NostrEvent)
                publishError?.let { throw it }
            }
            else -> Mockito.RETURNS_DEFAULTS.answer(invocation)
        }
    })

    private fun unlockRequest(id: String) =
        SupervisionApprovalManager.PendingRequest(supervised, "Device", id)

    @Test fun `a failed publish keeps the answer and a reconnect sends it`() = runBlocking {
        val store = Store()
        val status = connected()
        var failing = true
        val published = AtomicInteger()
        val relay = relay(status = status, onPublish = {
            if (failing) throw IllegalStateException("relay down")
            published.incrementAndGet()
        })
        val manager = SupervisionApprovalManager(
            keyManager(), crypto(), relay, prefs(store), configDao(), mock(SupervisionEndedSender::class.java)
        )

        val request = unlockRequest("req-1")
        manager.setPending(request)
        manager.respond(request, true)

        withTimeout(2_000) { while (store.json == null) delay(5) }
        delay(100)
        // The publish threw, so the decision is still owed - and still on disk.
        assertEquals("req-1", persisted(store).single().request.requestId)
        assertEquals(0, published.get())

        failing = false
        // StateFlow conflates: let the observer see the drop before the reconnect, or
        // distinctUntilChanged can collapse both assignments and never retry.
        status.value = mapOf("wss://relay.example" to false)
        delay(100)
        status.value = mapOf("wss://relay.example" to true)

        withTimeout(2_000) { while (published.get() == 0) delay(5) }
        withTimeout(2_000) { while (store.json != null) delay(5) }
    }

    @Test fun `a disable approval is published before the release is applied`() = runBlocking {
        val store = Store()
        val steps = java.util.Collections.synchronizedList(mutableListOf<String>())
        val manager = SupervisionApprovalManager(
            keyManager(), crypto(), relay(onPublish = { steps.add("publish") }), prefs(store),
            configDao(steps), mock(SupervisionEndedSender::class.java)
        )

        val request = SupervisionApprovalManager.PendingRequest(
            supervised, "Device", "req-2", SupervisionApprovalManager.RequestType.DISABLE
        )
        manager.setPending(request)
        manager.respond(request, true)

        withTimeout(2_000) { while (steps.size < 2) delay(5) }
        assertEquals(listOf("publish", "clear"), steps.toList())
        // The record is dropped after the release is applied, on the manager's dispatcher.
        withTimeout(2_000) { while (store.json != null) delay(5) }
        assertNull(store.json)
    }

    @Test fun `an approved disable also sends the supervision-ended notice`() = runBlocking {
        val store = Store()
        val ended = mock(SupervisionEndedSender::class.java)
        val manager = SupervisionApprovalManager(
            keyManager(), crypto(), relay(), prefs(store), configDao(), ended
        )
        val request = SupervisionApprovalManager.PendingRequest(
            supervised, "Device", "req-4", SupervisionApprovalManager.RequestType.DISABLE
        )
        manager.setPending(request)
        manager.respond(request, true)

        // The device may have dropped the request it is answered for (timed out, restarted), so
        // the durable 1063 notice is what guarantees it is released along with this side.
        fun sentTo(): List<Any?> = org.mockito.Mockito.mockingDetails(ended).invocations
            .filter { it.method.name == "send" }.map { it.arguments.first() }
        withTimeout(2_000) { while (sentTo().isEmpty()) delay(5) }
        assertEquals(listOf<Any?>(supervised), sentTo())
    }

    @Test fun `a denied disable sends no supervision-ended notice`() = runBlocking {
        val store = Store()
        val ended = mock(SupervisionEndedSender::class.java)
        val manager = SupervisionApprovalManager(
            keyManager(), crypto(), relay(), prefs(store), configDao(), ended
        )
        val request = SupervisionApprovalManager.PendingRequest(
            supervised, "Device", "req-5", SupervisionApprovalManager.RequestType.DISABLE
        )
        manager.setPending(request)
        manager.respond(request, false)

        // Once the answer has gone out its record is dropped; no release, so no notice.
        withTimeout(2_000) { while (store.json?.contains("req-5") == true) delay(5) }
        delay(50)
        assertEquals(0, org.mockito.Mockito.mockingDetails(ended).invocations.count { it.method.name == "send" })
    }

    @Test fun `an answer recorded before a crash is republished at start`() = runBlocking {
        val answer = SupervisionApprovalManager.StoredAnswer(
            SupervisionApprovalManager.PendingRequest(
                supervised, "Device", "req-3", SupervisionApprovalManager.RequestType.DISABLE
            ),
            approved = true,
            recordedAt = System.currentTimeMillis(),
        )
        val store = Store(Json.encodeToString(listOf(answer)))
        val steps = java.util.Collections.synchronizedList(mutableListOf<String>())

        SupervisionApprovalManager(
            keyManager(), crypto(), relay(onPublish = { steps.add("publish") }), prefs(store),
            configDao(steps), mock(SupervisionEndedSender::class.java)
        )

        withTimeout(2_000) { while (steps.size < 2) delay(5) }
        assertEquals(listOf("publish", "clear"), steps.toList())
        withTimeout(2_000) { while (store.json != null) delay(5) }
    }

    private fun persisted(store: Store): List<SupervisionApprovalManager.StoredAnswer> =
        Json.decodeFromString(store.json!!)

    @Test fun `a resent request that was already answered opens no second dialog`() {
        val manager = SupervisionApprovalManager(
            keyManager(), crypto(), relay(), prefs(Store()), configDao(), mock(SupervisionEndedSender::class.java)
        )
        val request = SupervisionApprovalManager.PendingRequest(supervised, "Phone", "req-1")
        manager.setPending(request)
        manager.respond(request, approved = true)

        // The device resends the same request id on reconnect.
        manager.setPending(request)

        assertNull(manager.pending.value)
    }

    @Test fun `distinct approvals queue but retries do not consume additional slots`() {
        val manager = SupervisionApprovalManager(
            keyManager(), crypto(), relay(), prefs(Store()), configDao(), mock(SupervisionEndedSender::class.java)
        )
        val first = unlockRequest("first")
        repeat(10) { manager.setPending(first) }
        manager.setPending(unlockRequest("second"))
        manager.claimPending(first)
        assertEquals(unlockRequest("second"), manager.pending.value)
    }

    @Test fun `expired requests and a burst from one device cannot crowd out another`() {
        val manager = SupervisionApprovalManager(
            keyManager(), crypto(), relay(), prefs(Store()), configDao(), mock(SupervisionEndedSender::class.java)
        )
        manager.setPending(unlockRequest("expired"), remainingMs = 0)
        assertNull(manager.pending.value)
        repeat(70) { manager.setPending(unlockRequest("id-$it")) }
        val other = unlockRequest("id-0").copy(fromPubkey = "other")
        manager.setPending(other)
        repeat(6) { manager.claimPending(unlockRequest("id-$it")) }
        assertEquals(other, manager.pending.value)
    }
}
