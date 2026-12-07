package com.letta.mobile.data.controller.node.iroh.push

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class HostVapidWebPushStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun concurrentConstructorsPublishOneDurableOwnerOnlyIdentity() {
        val first = CompletableFuture.supplyAsync { HostVapidKeyStore(directory).vapidPublicKeyBase64Url }
        val second = CompletableFuture.supplyAsync { HostVapidKeyStore(directory).vapidPublicKeyBase64Url }
        val key = first.get(10, TimeUnit.SECONDS)
        assertEquals(key, second.get(10, TimeUnit.SECONDS))
        assertEquals(key, HostVapidKeyStore(directory).vapidPublicKeyBase64Url)
        assertNotNull(decodePushPublicKey(key))
        assertTrue('=' !in key)
        val keyFile = directory.resolve("webpush-vapid.json")
        if ("posix" in keyFile.fileSystem.supportedFileAttributeViews()) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(keyFile))
        }
    }

    @Test
    fun aCorruptPrivateKeyIsNeverSilentlyRotated() {
        val keyFile = directory.resolve("webpush-vapid.json")
        val corrupt = """{"x509PublicKey":"broken","pkcs8PrivateKey":"broken"}"""
        writeOwnerOnlyPushFile(keyFile, corrupt)
        assertFails { HostVapidKeyStore(directory).vapidPublicKeyBase64Url }
        assertEquals(corrupt, readOwnerOnlyPushFile(keyFile))
    }
}
