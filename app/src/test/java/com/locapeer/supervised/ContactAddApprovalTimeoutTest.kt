package com.locapeer.supervised

import com.locapeer.crypto.CryptoUtils
import com.locapeer.crypto.KeyManager
import com.locapeer.data.dao.PeerSharingConfigDao
import com.locapeer.data.entity.PendingRequestEntity
import com.locapeer.nostr.NostrRelayClient
import com.locapeer.invite.ContactAddExecutor
import com.locapeer.invite.InviteData
import com.locapeer.settings.AppPreferences
import com.locapeer.settings.AppSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.never
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ContactAddApprovalTimeoutTest {
    @Test fun `simultaneous approvals stay ordered and stale clicks cannot approve the next request`() {
        val relay = mock(NostrRelayClient::class.java)
        `when`(relay.relayStatus).thenReturn(MutableStateFlow(emptyMap()))
        val manager = SupervisionApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java), relay,
            mock(AppPreferences::class.java), mock(PeerSharingConfigDao::class.java), mock(SupervisionEndedSender::class.java)
        )
        val first = SupervisionApprovalManager.PendingRequest("peer", "First", "1")
        val second = SupervisionApprovalManager.PendingRequest("peer", "Second", "2")
        manager.setPending(first)
        manager.setPending(second)
        manager.setPending(second) // retransmission is not a second dialog
        assertEquals(first, manager.pending.value)
        assertTrue(manager.claimPending(first))
        assertEquals(second, manager.pending.value)
        assertFalse(manager.claimPending(first))
        assertEquals(second, manager.pending.value)
        assertTrue(manager.claimPending(second))
        assertNull(manager.pending.value)
    }

    @Test fun `the disable answer is published before the supervisor clears its own flag`() = runBlocking {
        // Clearing first would leave a device gated after the supervisor released it, with
        // no request left for the supervisor to answer.
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val dao = mock(PeerSharingConfigDao::class.java, org.mockito.stubbing.Answer { invocation ->
            if (invocation.method.name == "clearSupervision") calls.add("clear")
            org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
        })
        val keyManager = mock(KeyManager::class.java)
        `when`(keyManager.ensureKeypair()).thenReturn("00" to "11")
        val crypto = mock(CryptoUtils::class.java, org.mockito.stubbing.Answer { invocation ->
            when (invocation.method.name) {
                "hexToBytes", "sha256", "schnorrSign" -> byteArrayOf(0)
                "nip44Encrypt" -> "encrypted"
                "bytesToHex" -> "event"
                else -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        })
        val relay = mock(NostrRelayClient::class.java, org.mockito.stubbing.Answer { invocation ->
            if (invocation.method.name == "publishEvent") calls.add("publish")
            if (invocation.method.name == "relayStatus" || invocation.method.name == "getRelayStatus") {
                MutableStateFlow(emptyMap<String, Boolean>()) // offline; no startup retry pass
            } else org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
        })
        var stored: String? = null
        val prefs = mock(AppPreferences::class.java, org.mockito.stubbing.Answer { invocation ->
            when (invocation.method.name) {
                "getPendingSupervisionAnswersJson" -> stored
                "setPendingSupervisionAnswersJson" -> stored = invocation.arguments[0] as String?
                else -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        })
        val manager = SupervisionApprovalManager(
            keyManager, crypto, relay, prefs, dao, mock(SupervisionEndedSender::class.java)
        )
        val disable = SupervisionApprovalManager.PendingRequest(
            "peer", "Device", "1", SupervisionApprovalManager.RequestType.DISABLE
        )
        manager.setPending(disable)
        manager.respond(disable, true)
        withTimeout(5_000) {
            while (calls.size < 2) kotlinx.coroutines.delay(10)
        }
        assertEquals(listOf("publish", "clear"), calls.toList())
    }

    @Test fun `only an approved disable clears supervision on the supervisor`() = runBlocking {
        val dao = mock(PeerSharingConfigDao::class.java)
        val relay = mock(NostrRelayClient::class.java)
        `when`(relay.relayStatus).thenReturn(MutableStateFlow(emptyMap()))
        val manager = SupervisionApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java), relay,
            mock(AppPreferences::class.java), dao, mock(SupervisionEndedSender::class.java)
        )
        val disable = SupervisionApprovalManager.PendingRequest(
            "peer", "Device", "1", SupervisionApprovalManager.RequestType.DISABLE
        )
        manager.applyApprovedRelease(disable, false)
        manager.applyApprovedRelease(disable.copy(type = SupervisionApprovalManager.RequestType.UNLOCK), true)
        verifyNoInteractions(dao)
        manager.applyApprovedRelease(disable, true)
        verify(dao).clearSupervision("peer")
    }

    @Test fun `contact adds still execute when supervision ends before the manager checks`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        `when`(prefs.settings).thenReturn(flowOf(AppSettings()))
        val executor = mock(ContactAddExecutor::class.java)
        val manager = ContactAddApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java), mock(NostrRelayClient::class.java),
            prefs, executor
        )
        val invite = InviteData("key", "Name", "relay", "key")
        val request = PendingRequestEntity("peer", "Peer", "relay")
        `when`(executor.performOutboundAdd(invite)).thenReturn(true)
        `when`(executor.completeInboundAccept(request, "RECEIVE", true)).thenReturn(true)
        var decisions = 0
        manager.requestAdd("key", "Name", ContactAddApprovalManager.AddAction.OutboundScan(invite)) {
            assertEquals(ContactAddApprovalManager.AddResult.COMPLETED, it)
            decisions++
        }
        verify(executor).performOutboundAdd(invite)
        manager.requestAdd("peer", "Peer", ContactAddApprovalManager.AddAction.InboundAccept(request, "RECEIVE", true)) {
            assertEquals(ContactAddApprovalManager.AddResult.COMPLETED, it)
            decisions++
        }
        verify(executor).completeInboundAccept(request, "RECEIVE", true)
        assertEquals(2, decisions)
    }

    @Test fun `failed direct execution does not report completion`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        `when`(prefs.settings).thenReturn(flowOf(AppSettings()))
        val executor = mock(ContactAddExecutor::class.java)
        val manager = ContactAddApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java), mock(NostrRelayClient::class.java),
            prefs, executor
        )
        val request = PendingRequestEntity("peer", "Peer", "relay")
        `when`(executor.completeInboundAccept(request, "RECEIVE", true)).thenReturn(false)
        var result: ContactAddApprovalManager.AddResult? = null
        manager.requestAdd("peer", "Peer", ContactAddApprovalManager.AddAction.InboundAccept(request, "RECEIVE", true)) {
            result = it
        }
        assertEquals(ContactAddApprovalManager.AddResult.FAILED, result)
    }

    @Test fun `cancel waits for persisted approvals to load`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val now = System.currentTimeMillis()
        `when`(prefs.getContactAddIntentsJson()).thenAnswer {
            runBlocking {
                started.complete(Unit)
                release.await()
            }
            """[{"requestId":"saved","contactPubkeyHex":"peer","contactName":"Peer","requestedAt":$now}]"""
        }
        val manager = ContactAddApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java), mock(NostrRelayClient::class.java),
            prefs, mock(ContactAddExecutor::class.java)
        )
        withTimeout(2_000) { started.await() }
        val cancel = async { manager.cancelPending("peer") }
        kotlinx.coroutines.yield()
        assertFalse(cancel.isCompleted)
        release.complete(Unit)
        withTimeout(2_000) { cancel.await() }
        verify(prefs).setContactAddIntentsJson(null)
        assertTrue(manager.pending.value.isEmpty())
    }

    @Test fun `approval waits for saved request and preserves reviewed inbound details`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val now = System.currentTimeMillis()
        `when`(prefs.getContactAddIntentsJson()).thenAnswer {
            runBlocking {
                started.complete(Unit)
                release.await()
            }
            """[{"requestId":"saved","contactPubkeyHex":"peer","contactName":"Peer","accept":{"senderPubkey":"peer","locationRole":"SEND","messagingEnabled":true,"request":{"senderPubkey":"peer","senderName":"Peer","senderRelayUrl":"relay","receivedAt":123}},"requestedAt":$now}]"""
        }
        val executor = mock(ContactAddExecutor::class.java)
        val manager = ContactAddApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java), mock(NostrRelayClient::class.java),
            prefs, executor
        )
        withTimeout(2_000) { started.await() }
        manager.handleResponse("saved", true)
        release.complete(Unit)
        withTimeout(5_000) {
            while (true) {
                try {
                    verify(executor).completeInboundAccept(
                        PendingRequestEntity("peer", "Peer", "relay", receivedAt = 123), "SEND", true, "saved"
                    )
                    break
                } catch (e: AssertionError) {
                    kotlinx.coroutines.delay(10)
                }
            }
        }
    }

    @Test fun `approval callback reports completion only after the add finishes`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        `when`(prefs.settings).thenReturn(flowOf(AppSettings(
            supervisedModeEnabled = true, supervisorPubkey = "supervisor"
        )))
        val keyManager = mock(KeyManager::class.java)
        `when`(keyManager.ensureKeypair()).thenReturn("00" to "11")
        val crypto = mock(CryptoUtils::class.java, org.mockito.stubbing.Answer { invocation ->
            when (invocation.method.name) {
                "hexToBytes", "sha256", "schnorrSign" -> byteArrayOf(0)
                "nip44Encrypt" -> "encrypted"
                "bytesToHex" -> "event"
                else -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        })
        val executor = mock(ContactAddExecutor::class.java)
        val invite = InviteData("key", "Name", "relay", "key")
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val manager = ContactAddApprovalManager(keyManager, crypto, mock(NostrRelayClient::class.java), prefs, executor)
        val result = CompletableDeferred<ContactAddApprovalManager.AddResult>()
        manager.requestAdd("key", "Name", ContactAddApprovalManager.AddAction.OutboundScan(invite)) {
            result.complete(it)
        }
        val requestId = manager.pending.value.single().requestId
        `when`(executor.performOutboundAdd(invite, requestId)).thenAnswer {
            runBlocking {
                started.complete(Unit)
                release.await()
            }
            true
        }
        manager.handleResponse(requestId, true)
        withTimeout(2_000) { started.await() }
        assertFalse(result.isCompleted)
        release.complete(Unit)
        assertEquals(ContactAddApprovalManager.AddResult.COMPLETED, withTimeout(5_000) { result.await() })
    }

    // Block body on purpose: the last statement returns the Mockito mock, and a JUnit test must
    // be void, which an expression body would make it not.
    @Test fun `a second add for a contact that is already running reports the real outcome`() {
        runBlocking {
            val prefs = mock(AppPreferences::class.java)
            `when`(prefs.settings).thenReturn(flowOf(AppSettings(
                supervisedModeEnabled = true, supervisorPubkey = "supervisor"
            )))
            val keyManager = mock(KeyManager::class.java)
            `when`(keyManager.ensureKeypair()).thenReturn("00" to "11")
            val crypto = mock(CryptoUtils::class.java, org.mockito.stubbing.Answer { invocation ->
                when (invocation.method.name) {
                    "hexToBytes", "sha256", "schnorrSign" -> byteArrayOf(0)
                    "nip44Encrypt" -> "encrypted"
                    "bytesToHex" -> "event"
                    else -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
                }
            })
            val executor = mock(ContactAddExecutor::class.java)
            val invite = InviteData("key", "Name", "relay", "key")
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val manager = ContactAddApprovalManager(
                keyManager, crypto, mock(NostrRelayClient::class.java), prefs, executor
            )
            val first = CompletableDeferred<ContactAddApprovalManager.AddResult>()
            manager.requestAdd("key", "Name", ContactAddApprovalManager.AddAction.OutboundScan(invite)) {
                first.complete(it)
            }
            val requestId = manager.pending.value.single().requestId
            `when`(executor.performOutboundAdd(invite, requestId)).thenAnswer {
                runBlocking {
                    started.complete(Unit)
                    release.await()
                }
                true
            }
            manager.handleResponse(requestId, true)
            withTimeout(2_000) { started.await() }

            val second = CompletableDeferred<ContactAddApprovalManager.AddResult>()
            manager.requestAdd("key", "Name", ContactAddApprovalManager.AddAction.OutboundScan(invite)) {
                second.complete(it)
            }
            // A duplicate tap must wait for the running add, not report a failure beside it.
            assertFalse(second.isCompleted)
            assertEquals(1, manager.pending.value.size)

            release.complete(Unit)
            assertEquals(ContactAddApprovalManager.AddResult.COMPLETED, withTimeout(5_000) { first.await() })
            assertEquals(ContactAddApprovalManager.AddResult.COMPLETED, withTimeout(5_000) { second.await() })
            verify(executor, org.mockito.Mockito.times(1)).performOutboundAdd(invite, requestId)
        }
    }

    @Test fun `duplicate responses cannot remove an add while execution is running`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        val now = System.currentTimeMillis()
        `when`(prefs.getContactAddIntentsJson()).thenReturn(
            """[{"requestId":"saved","contactPubkeyHex":"peer","contactName":"Peer","accept":{"senderPubkey":"peer","locationRole":"SEND","messagingEnabled":true,"request":{"senderPubkey":"peer","senderName":"Peer","senderRelayUrl":"relay","receivedAt":123}},"requestedAt":$now}]"""
        )
        val executor = mock(ContactAddExecutor::class.java)
        val request = PendingRequestEntity("peer", "Peer", "relay", receivedAt = 123)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        `when`(executor.completeInboundAccept(request, "SEND", true, "saved")).thenAnswer {
            runBlocking {
                started.complete(Unit)
                release.await()
            }
            true
        }
        val manager = ContactAddApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java), mock(NostrRelayClient::class.java),
            prefs, executor
        )
        manager.handleResponse("saved", true)
        withTimeout(2_000) { started.await() }
        manager.handleResponse("saved", true)
        manager.handleResponse("saved", false)
        manager.cancelPending("peer")
        assertEquals(1, manager.pending.value.size)
        verify(prefs, org.mockito.Mockito.never()).setContactAddIntentsJson(null)
        release.complete(Unit)
        withTimeout(5_000) {
            while (manager.pending.value.isNotEmpty()) kotlinx.coroutines.delay(10)
        }
        verify(executor, org.mockito.Mockito.times(1)).completeInboundAccept(request, "SEND", true, "saved")
        verify(prefs).setContactAddIntentsJson(null)
    }

    @Test fun `removing a contact withdraws their pending add`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        val now = System.currentTimeMillis()
        fun scan(id: String, key: String) =
            """{"requestId":"$id","contactPubkeyHex":"$key","contactName":"$key","scan":{"d":"$key","n":"$key","r":"relay","p":"$key"},"requestedAt":$now}"""
        `when`(prefs.getContactAddIntentsJson()).thenReturn("[${scan("1", "peer")},${scan("2", "other")}]")
        val executor = mock(ContactAddExecutor::class.java)
        val manager = ContactAddApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java), mock(NostrRelayClient::class.java),
            prefs, executor
        )
        manager.forgetContact("PEER")
        assertEquals(listOf("other"), manager.pending.value.map { it.contactPubkeyHex })
        // A late approval must not bring the removed contact back.
        manager.handleResponse("1", true)
        kotlinx.coroutines.delay(100)
        verifyNoInteractions(executor)
    }

    @Test fun `restored approval keeps remaining time from its original request time`() {
        assertEquals(CONTACT_ADD_TIMEOUT_MS, contactAddTimeoutDelayMs(100_000L, 100_000L))
        assertEquals(CONTACT_ADD_TIMEOUT_MS - 25_000L, contactAddTimeoutDelayMs(100_000L, 125_000L))
        assertEquals(0L, contactAddTimeoutDelayMs(100_000L, 100_000L + CONTACT_ADD_TIMEOUT_MS + 1))
    }

    @Test fun `queued add outlives the answer window the receiver accepts`() {
        // HeartbeatReceiver drops contact-add answers older than 300 s; the intent must still
        // exist when such an answer arrives, or an approval is silently lost.
        assertTrue(CONTACT_ADD_TIMEOUT_MS > 300_000L)
    }

    @Test fun `approval is written to disk before the physical add starts`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        `when`(prefs.settings).thenReturn(flowOf(AppSettings(
            supervisedModeEnabled = true, supervisorPubkey = "supervisor"
        )))
        val keyManager = mock(KeyManager::class.java)
        `when`(keyManager.ensureKeypair()).thenReturn("00" to "11")
        val crypto = mock(CryptoUtils::class.java, org.mockito.stubbing.Answer { invocation ->
            when (invocation.method.name) {
                "hexToBytes", "sha256", "schnorrSign" -> byteArrayOf(0)
                "nip44Encrypt" -> "encrypted"
                "bytesToHex" -> "event"
                else -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        })
        val persisted = java.util.Collections.synchronizedList(mutableListOf<String?>())
        `when`(prefs.setContactAddIntentsJson(any())).thenAnswer { invocation ->
            persisted.add(invocation.arguments[0] as String?)
            Unit
        }
        val invite = InviteData("key", "Name", "relay", "key")
        var approvalOnDiskBeforeAdd = false
        val executor = mock(ContactAddExecutor::class.java)
        val manager = ContactAddApprovalManager(
            keyManager, crypto, mock(NostrRelayClient::class.java), prefs, executor
        )
        manager.requestAdd("key", "Name", ContactAddApprovalManager.AddAction.OutboundScan(invite)) { }
        val requestId = manager.pending.value.single().requestId
        `when`(executor.performOutboundAdd(invite, requestId)).thenAnswer {
            // If the process died right here, startup must find the approval on disk.
            approvalOnDiskBeforeAdd = persisted.lastOrNull()?.contains("\"approvedAt\"") == true
            true
        }
        manager.handleResponse(requestId, true)
        withTimeout(5_000) {
            while (!approvalOnDiskBeforeAdd) kotlinx.coroutines.delay(10)
        }
        assertTrue(approvalOnDiskBeforeAdd)
    }

    @Test fun `an inbound accept whose reply failed keeps the add for retry and reports success`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        `when`(prefs.settings).thenReturn(flowOf(AppSettings(
            supervisedModeEnabled = true, supervisorPubkey = "supervisor"
        )))
        val keyManager = mock(KeyManager::class.java)
        `when`(keyManager.ensureKeypair()).thenReturn("00" to "11")
        val crypto = mock(CryptoUtils::class.java, org.mockito.stubbing.Answer { invocation ->
            when (invocation.method.name) {
                "hexToBytes", "sha256", "schnorrSign" -> byteArrayOf(0)
                "nip44Encrypt" -> "encrypted"
                "bytesToHex" -> "event"
                else -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        })
        val executor = mock(ContactAddExecutor::class.java)
        val request = PendingRequestEntity("peer", "Peer", "relay", receivedAt = 123)
        val manager = ContactAddApprovalManager(
            keyManager, crypto, mock(NostrRelayClient::class.java), prefs, executor
        )
        val result = CompletableDeferred<ContactAddApprovalManager.AddResult>()
        manager.requestAdd(
            "peer", "Peer", ContactAddApprovalManager.AddAction.InboundAccept(request, "SEND", true)
        ) { result.complete(it) }
        val requestId = manager.pending.value.single().requestId
        // The accept committed (receipt written) but the reply could not be sent.
        `when`(executor.completeInboundAccept(request, "SEND", true, requestId)).thenReturn(false)
        `when`(executor.hasReceipt(requestId)).thenReturn(true)

        manager.handleResponse(requestId, true)

        // The contact exists, so the user's action succeeded even though the reply is owed.
        assertEquals(ContactAddApprovalManager.AddResult.COMPLETED, withTimeout(5_000) { result.await() })
        assertTrue(manager.pending.value.any { it.requestId == requestId })
        // Kept on disk (never cleared) so the next recovery resends the reply.
        verify(prefs, never()).setContactAddIntentsJson(null)
    }

    // The kept intent already reported COMPLETED; attaching to it would leave this caller waiting.
    @Test fun `a repeat accept whose reply is owed finishes instead of waiting`() {
        runBlocking {
            val prefs = mock(AppPreferences::class.java)
            `when`(prefs.settings).thenReturn(flowOf(AppSettings(
                supervisedModeEnabled = true, supervisorPubkey = "supervisor"
            )))
            val keyManager = mock(KeyManager::class.java)
            `when`(keyManager.ensureKeypair()).thenReturn("00" to "11")
            val crypto = mock(CryptoUtils::class.java, org.mockito.stubbing.Answer { invocation ->
                when (invocation.method.name) {
                    "hexToBytes", "sha256", "schnorrSign" -> byteArrayOf(0)
                    "nip44Encrypt" -> "encrypted"
                    "bytesToHex" -> "event"
                    else -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
                }
            })
            val executor = mock(ContactAddExecutor::class.java)
            val request = PendingRequestEntity("peer", "Peer", "relay", receivedAt = 123)
            val manager = ContactAddApprovalManager(
                keyManager, crypto, mock(NostrRelayClient::class.java), prefs, executor
            )
            val first = CompletableDeferred<ContactAddApprovalManager.AddResult>()
            manager.requestAdd(
                "peer", "Peer", ContactAddApprovalManager.AddAction.InboundAccept(request, "SEND", true)
            ) { first.complete(it) }
            val requestId = manager.pending.value.single().requestId
            `when`(executor.completeInboundAccept(request, "SEND", true, requestId)).thenReturn(false)
            `when`(executor.hasReceipt(requestId)).thenReturn(true)

            manager.handleResponse(requestId, true)
            assertEquals(ContactAddApprovalManager.AddResult.COMPLETED, withTimeout(5_000) { first.await() })

            val second = CompletableDeferred<ContactAddApprovalManager.AddResult>()
            manager.requestAdd(
                "peer", "Peer", ContactAddApprovalManager.AddAction.InboundAccept(request, "SEND", true)
            ) { second.complete(it) }
            // The add itself finished; only its reply is retried, so the caller gets that result
            // and the accept is not run a second time.
            assertEquals(ContactAddApprovalManager.AddResult.COMPLETED, withTimeout(5_000) { second.await() })
            verify(executor, org.mockito.Mockito.times(1))
                .completeInboundAccept(request, "SEND", true, requestId)
        }
    }

    // A scan and an accept are different work: one must never report the other as done.
    @Test fun `an inbound accept is not reported complete by a running scan for the same contact`() {
        runBlocking {
            val prefs = mock(AppPreferences::class.java)
            `when`(prefs.settings).thenReturn(flowOf(AppSettings(
                supervisedModeEnabled = true, supervisorPubkey = "supervisor"
            )))
            val keyManager = mock(KeyManager::class.java)
            `when`(keyManager.ensureKeypair()).thenReturn("00" to "11")
            val crypto = mock(CryptoUtils::class.java, org.mockito.stubbing.Answer { invocation ->
                when (invocation.method.name) {
                    "hexToBytes", "sha256", "schnorrSign" -> byteArrayOf(0)
                    "nip44Encrypt" -> "encrypted"
                    "bytesToHex" -> "event"
                    else -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
                }
            })
            val executor = mock(ContactAddExecutor::class.java)
            val invite = InviteData("key", "Name", "relay", "key")
            val request = PendingRequestEntity("key", "Name", "relay", receivedAt = 42)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val manager = ContactAddApprovalManager(
                keyManager, crypto, mock(NostrRelayClient::class.java), prefs, executor
            )
            val scan = CompletableDeferred<ContactAddApprovalManager.AddResult>()
            manager.requestAdd("key", "Name", ContactAddApprovalManager.AddAction.OutboundScan(invite)) {
                scan.complete(it)
            }
            val requestId = manager.pending.value.single().requestId
            `when`(executor.performOutboundAdd(invite, requestId)).thenAnswer {
                runBlocking {
                    started.complete(Unit)
                    release.await()
                }
                true
            }
            manager.handleResponse(requestId, true)
            withTimeout(2_000) { started.await() }

            val accept = CompletableDeferred<ContactAddApprovalManager.AddResult>()
            manager.requestAdd("key", "Name", ContactAddApprovalManager.AddAction.InboundAccept(request, "RECEIVE", true)) {
                accept.complete(it)
            }
            assertEquals(ContactAddApprovalManager.AddResult.FAILED, withTimeout(5_000) { accept.await() })
            val changedScan = CompletableDeferred<ContactAddApprovalManager.AddResult>()
            manager.requestAdd(
                "key", "Name",
                ContactAddApprovalManager.AddAction.OutboundScan(invite.copy(relayUrl = "other-relay"))
            ) { changedScan.complete(it) }
            assertEquals(ContactAddApprovalManager.AddResult.FAILED, withTimeout(5_000) { changedScan.await() })
            // Only the original scan is queued.
            assertEquals(listOf(requestId), manager.pending.value.map { it.requestId })

            release.complete(Unit)
            assertEquals(ContactAddApprovalManager.AddResult.COMPLETED, withTimeout(5_000) { scan.await() })
            verify(executor, org.mockito.Mockito.times(1)).performOutboundAdd(invite, requestId)
        }
    }

    @Test fun `an approved add resumes after a process death`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        val now = System.currentTimeMillis()
        val invite = InviteData("key", "Name", "relay", "key")
        `when`(prefs.getContactAddIntentsJson()).thenReturn(
            Json.encodeToString(
                listOf(
                    ContactAddApprovalManager.StoredContactAddIntent(
                        requestId = "a1",
                        contactPubkeyHex = "key",
                        contactName = "Name",
                        scan = invite,
                        requestedAt = now,
                        approvedAt = now
                    )
                )
            )
        )
        val executor = mock(ContactAddExecutor::class.java)
        `when`(executor.performOutboundAdd(invite, "a1")).thenReturn(true)
        ContactAddApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java),
            mock(NostrRelayClient::class.java), prefs, executor
        )
        // The add and the drop that follows it happen in the manager's background scope, so
        // wait for both before asserting: observing the add alone can win the race against
        // the queue removal that persists null a moment later.
        withTimeout(10_000) {
            while (true) {
                try {
                    verify(executor).performOutboundAdd(invite, "a1")
                    // The recovered intent is dropped once the add completes.
                    verify(prefs).setContactAddIntentsJson(null)
                    break
                } catch (_: AssertionError) {
                    kotlinx.coroutines.delay(10)
                }
            }
        }
    }

    @Test fun `an approved add older than the recovery window is not resumed`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        val now = System.currentTimeMillis()
        val old = now - APPROVED_RECOVERY_WINDOW_MS - 1
        `when`(prefs.getContactAddIntentsJson()).thenReturn(
            Json.encodeToString(
                listOf(
                    ContactAddApprovalManager.StoredContactAddIntent(
                        requestId = "a1",
                        contactPubkeyHex = "key",
                        contactName = "Name",
                        scan = InviteData("key", "Name", "relay", "key"),
                        requestedAt = old,
                        approvedAt = old
                    )
                )
            )
        )
        val executor = mock(ContactAddExecutor::class.java)
        val manager = ContactAddApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java),
            mock(NostrRelayClient::class.java), prefs, executor
        )
        withTimeout(5_000) {
            while (true) {
                try {
                    // Pruning the stale intent persists the empty queue.
                    verify(prefs).setContactAddIntentsJson(null)
                    break
                } catch (_: AssertionError) {
                    kotlinx.coroutines.delay(10)
                }
            }
        }
        verify(executor, never()).performOutboundAdd(InviteData("key", "Name", "relay", "key"))
        assertTrue(manager.pending.value.isEmpty())
    }

    @Test fun `an owed accept reply is resent when a relay reconnects`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        `when`(prefs.settings).thenReturn(flowOf(AppSettings(
            supervisedModeEnabled = true, supervisorPubkey = "supervisor"
        )))
        val keyManager = mock(KeyManager::class.java)
        `when`(keyManager.ensureKeypair()).thenReturn("00" to "11")
        val crypto = mock(CryptoUtils::class.java, org.mockito.stubbing.Answer { invocation ->
            when (invocation.method.name) {
                "hexToBytes", "sha256", "schnorrSign" -> byteArrayOf(0)
                "nip44Encrypt" -> "encrypted"
                "bytesToHex" -> "event"
                else -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        })
        // Starts offline, so only the single reconnection below can trigger the retry.
        val status = MutableStateFlow(mapOf("wss://relay.example" to false))
        val relay = mock(NostrRelayClient::class.java, org.mockito.stubbing.Answer { invocation ->
            when (invocation.method.name) {
                "relayStatus", "getRelayStatus" -> status
                "publishEvent" -> null // void: returning Unit makes Mockito reject the call
                else -> org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        })
        val executor = mock(ContactAddExecutor::class.java)
        val request = PendingRequestEntity("peer", "Peer", "relay", receivedAt = 123)
        val manager = ContactAddApprovalManager(keyManager, crypto, relay, prefs, executor)
        val result = CompletableDeferred<ContactAddApprovalManager.AddResult>()
        manager.requestAdd(
            "peer", "Peer", ContactAddApprovalManager.AddAction.InboundAccept(request, "SEND", true)
        ) { result.complete(it) }
        val requestId = manager.pending.value.single().requestId
        // The first attempt commits the accept but cannot publish the reply; a later resend works.
        val attempts = AtomicInteger()
        `when`(executor.completeInboundAccept(request, "SEND", true, requestId)).thenAnswer {
            attempts.incrementAndGet() > 1
        }
        `when`(executor.hasReceipt(requestId)).thenReturn(true)

        manager.handleResponse(requestId, true)

        assertEquals(ContactAddApprovalManager.AddResult.COMPLETED, withTimeout(5_000) { result.await() })
        assertTrue(manager.pending.value.any { it.requestId == requestId })
        assertEquals(1, attempts.get())

        // No restart: the same process must resend the reply as soon as a relay is back.
        status.value = mapOf("wss://relay.example" to true)
        withTimeout(5_000) { while (manager.pending.value.isNotEmpty()) kotlinx.coroutines.delay(10) }
        assertEquals(2, attempts.get())
        // The reply is out, so the kept intent is gone from disk.
        verify(prefs).setContactAddIntentsJson(null)
    }

    @Test fun `an owed accept reply survives a restart hours later`() = runBlocking {
        val prefs = mock(AppPreferences::class.java)
        val twoHoursAgo = System.currentTimeMillis() - 2 * 60 * 60_000L
        val request = PendingRequestEntity("peer", "Peer", "relay", receivedAt = 123)
        `when`(prefs.getContactAddIntentsJson()).thenReturn(
            Json.encodeToString(
                listOf(
                    ContactAddApprovalManager.StoredContactAddIntent(
                        requestId = "a1",
                        contactPubkeyHex = "peer",
                        contactName = "Peer",
                        accept = ContactAddApprovalManager.StoredAccept(
                            "peer", "SEND", messagingEnabled = true, request = request
                        ),
                        requestedAt = twoHoursAgo,
                        approvedAt = twoHoursAgo
                    )
                )
            )
        )
        val executor = mock(ContactAddExecutor::class.java)
        // The accept committed before the crash; only its TRACK_ACCEPT is still owed.
        `when`(executor.hasReceipt("a1")).thenReturn(true)
        `when`(executor.completeInboundAccept(request, "SEND", true, "a1")).thenReturn(true)
        ContactAddApprovalManager(
            mock(KeyManager::class.java), mock(CryptoUtils::class.java),
            mock(NostrRelayClient::class.java), prefs, executor
        )
        withTimeout(5_000) {
            while (true) {
                try {
                    verify(executor).completeInboundAccept(request, "SEND", true, "a1")
                    break
                } catch (_: AssertionError) {
                    kotlinx.coroutines.delay(10)
                }
            }
        }
        // Sent on recovery, so nothing is left owed on disk.
        withTimeout(5_000) {
            while (true) {
                try {
                    verify(prefs).setContactAddIntentsJson(null)
                    break
                } catch (_: AssertionError) {
                    kotlinx.coroutines.delay(10)
                }
            }
        }
    }

    @Test fun `an owed reply is retried longer than an unexecuted approval`() {
        // An owed reply only republishes an answer; an approval that never ran would add a
        // contact, so it keeps the short window.
        assertTrue(OWED_REPLY_WINDOW_MS > APPROVED_RECOVERY_WINDOW_MS)
        assertTrue(OWED_REPLY_WINDOW_MS >= 12 * 60 * 60_000L)
    }
}
