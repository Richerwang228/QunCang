package com.wangzexiang.quncang.storage

import com.wangzexiang.quncang.integrity.HashVerifier
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.runBlocking

class SafOutputStoreTest {
    private val parent = SafeDocumentHandle.transient("tree:test")
    private val policy = OutputNamePolicy()
    private val verifier = HashVerifier()

    @Test fun providerWithoutRenameStillPublishesAfterReopenVerification() = runBlocking {
        val provider = FakeDocumentsProvider(rename = CapabilitySupport.UNSUPPORTED)
        val payload = "archive payload".toByteArray()
        val result = SafOutputStore(provider).publish(
            parent,
            "application/octet-stream",
            policy.choose("archive.bin", "1"),
            verifier.source({ ByteArrayInputStream(payload) }, payload.size.toLong()),
            { ByteArrayInputStream(payload) },
            attemptGeneration = 4,
        )

        val published = result as SafPublishResult.Published
        assertEquals(CapabilitySupport.UNKNOWN, published.renameCapability)
        assertEquals(4, published.attemptGeneration)
        assertEquals(payload.size.toLong(), published.copyEvidence.hash.byteLength)
        assertEquals(PublishMode.VERIFIED_FALLBACK_COPY, published.mode)
        assertTrue(published.stagingHandle != null && provider.exists(published.stagingHandle))
        // Staging cleanup is intentionally not exposed here: production deletion must go
        // through the owner-scoped durable cleanup journal in core-jobs.
        assertTrue(provider.exists(published.stagingHandle!!))
        assertFalse(published.toString().contains("tree:test"))
    }

    @Test fun corruptedProviderCopyIsTypedAndNeverPublished() = runBlocking {
        val provider = FakeDocumentsProvider(corruptOnRead = true)
        val payload = "source".toByteArray()
        val result = SafOutputStore(provider).publish(
            parent,
            "application/octet-stream",
            policy.choose("file.bin", "2"),
            verifier.source({ ByteArrayInputStream(payload) }, payload.size.toLong()),
            { ByteArrayInputStream(payload) },
            attemptGeneration = 0,
            probedCapabilities = verifiedCapabilities(CapabilitySupport.UNSUPPORTED),
        )

        assertEquals(PublishFailureCode.TARGET_HASH_MISMATCH, (result as SafPublishResult.Failed).code)
        assertFalse(result.toString().contains("source"))
    }

    @Test fun crashAfterCloseCanRecoverWithoutRecopying() = runBlocking {
        val provider = FakeDocumentsProvider()
        val payload = "durable".toByteArray()
        val source = verifier.source({ ByteArrayInputStream(payload) }, payload.size.toLong())
        var stage: SafeDocumentHandle? = null
        val crash = runCatching {
            SafOutputStore(provider).publish(
                parent,
                "application/octet-stream",
                policy.choose("file.bin", "3"),
                source,
                { ByteArrayInputStream(payload) },
                attemptGeneration = 7,
                probedCapabilities = verifiedCapabilities(CapabilitySupport.UNSUPPORTED),
            ) {
                if (it.phase == PublishPhase.STAGE_CREATED) stage = it.document
                if (it.phase == PublishPhase.STAGE_CLOSED) error("simulated-process-death")
            }
        }
        assertTrue(crash.isFailure)

        val recovered = SafOutputStore(provider).recoverVerifiedStage(
            parent, "application/octet-stream", policy.choose("file.bin", "3"), source,
            stage!!, 7, verifiedCapabilities(CapabilitySupport.UNSUPPORTED),
        )
        assertTrue(recovered is SafPublishResult.Published)
        assertEquals(2, provider.writeOpenCount)
    }

    @Test fun providerFlagsAreHintsAndCapabilityDiscoveryHasNoSideEffects() {
        val provider = FakeDocumentsProvider(
            rename = CapabilitySupport.SUPPORTED,
            actualRenameWorks = false,
        )
        val probe = DocumentCapabilityProbe(provider).probe(parent)

        assertEquals(CapabilitySupport.SUPPORTED, probe.flagHint?.rename)
        assertEquals(CapabilitySupport.UNKNOWN, probe.rename)
        assertTrue(probe.basicOperationsVerified)
        assertEquals(0, provider.documentCount)
    }

    @Test fun crashDiscoveryAdoptsOnlyUniqueTokenAndHashMatchingCandidate() {
        val provider = FakeDocumentsProvider(rename = CapabilitySupport.UNSUPPORTED)
        val payload = "verified-candidate".toByteArray()
        val source = verifier.source({ ByteArrayInputStream(payload) }, payload.size.toLong())
        val token = "0123456789abcdef"
        fun child(name: String, bytes: ByteArray) = provider.createDocument(parent, "application/octet-stream", name).also { handle ->
            provider.openForWrite(handle).use { it.write(bytes) }
        }
        child("wrong.ta-$token-g2.bin", "wrong".toByteArray())
        val expected = child("right.ta-$token-g2.bin", payload)

        val found = SafOutputStore(provider).discoverVerifiedCrashCandidate(parent, token, source, 2)
        assertEquals(expected, (found as SafPublishResult.Published).handle)

        child("duplicate.ta-$token-g2.bin", payload)
        assertEquals(null, SafOutputStore(provider).discoverVerifiedCrashCandidate(parent, token, source, 2))
    }

    @Test fun renameSucceededBeforeCheckpointCrashIsHashDiscoveredAfterProcessReopen() = runBlocking {
        val provider = FakeDocumentsProvider(rename = CapabilitySupport.SUPPORTED)
        val payload = "rename-crash".toByteArray()
        val source = verifier.source({ ByteArrayInputStream(payload) }, payload.size.toLong())
        val token = "fedcba9876543210"
        runCatching {
            SafOutputStore(provider).publish(
                parent, "application/octet-stream", policy.choose("x.bin", "x"), source,
                { ByteArrayInputStream(payload) }, 5, verifiedCapabilities(CapabilitySupport.SUPPORTED), token,
            ) { if (it.phase == PublishPhase.RENAMED) error("kill-before-checkpoint") }
        }
        assertTrue(SafOutputStore(provider).inspectCrashCandidates(parent, token, source, 5).adopted != null)
    }

    @Test fun createSucceededBeforeCheckpointCrashIsQuarantinedNotAdopted() = runBlocking {
        val provider = FakeDocumentsProvider(rename = CapabilitySupport.UNSUPPORTED)
        val payload = "create-crash".toByteArray()
        val source = verifier.source({ ByteArrayInputStream(payload) }, payload.size.toLong())
        val token = "0011223344556677"
        runCatching {
            SafOutputStore(provider).publish(
                parent, "application/octet-stream", policy.choose("x.bin", "x"), source,
                { ByteArrayInputStream(payload) }, 6, verifiedCapabilities(CapabilitySupport.UNSUPPORTED), token,
            ) { if (it.phase == PublishPhase.FINAL_CREATED) error("kill-before-checkpoint") }
        }
        val discovery = SafOutputStore(provider).inspectCrashCandidates(parent, token, source, 6)
        assertEquals(null, discovery.adopted)
        assertEquals(0, discovery.cleanup.size)
        assertEquals(1, discovery.quarantined.size)
    }

    @Test fun finalNameIsCreatedOnlyAfterStagingReopenVerified() = runBlocking {
        val provider = FakeDocumentsProvider(rename = CapabilitySupport.UNSUPPORTED, actualRenameWorks = false)
        val payload = "ordered".toByteArray()
        val phases = mutableListOf<PublishPhase>()
        val result = SafOutputStore(provider).publish(
            parent, "application/octet-stream", policy.choose("final.bin", "4"),
            verifier.source({ ByteArrayInputStream(payload) }, payload.size.toLong()),
            { ByteArrayInputStream(payload) }, 1,
        ) { phases += it.phase }

        assertTrue(result is SafPublishResult.Published)
        assertTrue(phases.indexOf(PublishPhase.FINAL_CREATED) > phases.indexOf(PublishPhase.STAGE_REOPEN_VERIFIED))
    }

    private fun verifiedCapabilities(rename: CapabilitySupport) = DocumentCapabilityProbeResult(
        basicOperationsVerified = true,
        rename = rename,
        delete = CapabilitySupport.SUPPORTED,
        flagHint = null,
    )

    private class FakeDocumentsProvider(
        rename: CapabilitySupport = CapabilitySupport.UNKNOWN,
        private val corruptOnRead: Boolean = false,
        private val actualRenameWorks: Boolean = rename != CapabilitySupport.UNSUPPORTED,
        private val failWrite: Boolean = false,
        private val failRead: Boolean = false,
    ) : DocumentsContractGateway {
        private val documentCapabilities = DocumentCapabilities(CapabilitySupport.SUPPORTED, rename, CapabilitySupport.SUPPORTED)
        private val bytes = linkedMapOf<SafeDocumentHandle, ByteArray>()
        private val names = linkedMapOf<SafeDocumentHandle, String>()
        var latestHandle: SafeDocumentHandle? = null
        var writeOpenCount = 0
        val documentCount get() = bytes.size

        override fun capabilities(document: SafeDocumentHandle) = documentCapabilities

        override fun createDocument(parent: SafeDocumentHandle, mimeType: String, displayName: String): SafeDocumentHandle =
            SafeDocumentHandle.transient("document:${bytes.size}").also {
                bytes[it] = byteArrayOf(); names[it] = displayName; latestHandle = it
            }

        override fun openForWrite(document: SafeDocumentHandle): OutputStream {
            if (failWrite) error("provider-write-failure")
            writeOpenCount++
            return object : ByteArrayOutputStream() {
                override fun close() { bytes[document] = toByteArray(); super.close() }
            }
        }

        override fun openForRead(document: SafeDocumentHandle): InputStream {
            if (failRead) error("provider-reopen-failure")
            val value = bytes.getValue(document).copyOf()
            if (corruptOnRead && value.isNotEmpty()) value[value.lastIndex] = (value.last() + 1).toByte()
            return ByteArrayInputStream(value)
        }

        override fun metadata(document: SafeDocumentHandle) = DocumentMetadata(names.getValue(document), bytes.getValue(document).size.toLong())
        override fun rename(document: SafeDocumentHandle, displayName: String): SafeDocumentHandle {
            if (!actualRenameWorks) throw DocumentOperationException(DocumentFailureCode.RENAME_UNSUPPORTED)
            return document.also { names[it] = displayName }
        }
        override fun delete(document: SafeDocumentHandle): Boolean {
            names.remove(document)
            return bytes.remove(document) != null
        }
        override fun listChildren(parent: SafeDocumentHandle): List<DocumentChild> = bytes.keys.map {
            DocumentChild(it, metadata(it))
        }
        fun exists(document: SafeDocumentHandle) = document in bytes
    }
}
