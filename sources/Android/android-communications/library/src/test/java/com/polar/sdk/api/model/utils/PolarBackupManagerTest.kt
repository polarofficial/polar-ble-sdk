package com.polar.sdk.api.model.utils

import com.polar.androidcommunications.api.ble.BleDeviceListener
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpClient
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpUtils.PftpProtocolError
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpUtils.PftpResponseError
import com.polar.sdk.impl.utils.PolarBackupManager
import com.polar.sdk.impl.utils.PolarBackupManager.BackupFileData
import com.polar.sdk.impl.utils.PolarFileUtils
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert
import org.junit.Test
import protocol.PftpRequest
import protocol.PftpResponse.*
import java.io.ByteArrayOutputStream

class PolarBackupManagerTest {

    private val mockClient = mockk<BlePsFtpClient>()

    private val restoreFile = BackupFileData(byteArrayOf(1, 2, 3), "/U/0/SLEEP/", "SCHIST.BPB")

    private fun readback(data: ByteArray) = ByteArrayOutputStream().apply { write(data) }

    @Test
    fun `restore records folder failure and continues with next file`() = runTest {
        val first = BackupFileData(byteArrayOf(1), "/U/0/SLEEP/", "A.BPB")
        val second = BackupFileData(byteArrayOf(2), "/U/0/ACTIVITY/", "B.BPB")
        val listener = mockk<BleDeviceListener>()
        mockkObject(PolarFileUtils)
        try {
            coEvery { PolarFileUtils.createFolder(any(), any(), any(), any()) } answers {
                if (secondArg<String>() == first.directory) throw IllegalStateException("folder failed")
            }
            every { mockClient.write(any(), any()) } returns flowOf(1L)
            val error = Assert.assertThrows(Exception::class.java) {
                runBlocking { PolarBackupManager(mockClient).restoreBackup("id", listOf(first, second), listener) }
            }
            Assert.assertTrue(error.message.orEmpty().contains("/U/0/SLEEP/A.BPB"))
            Assert.assertTrue(error.cause?.cause is IllegalStateException)
            verify(exactly = 1) {
                mockClient.write(match { PftpRequest.PbPFtpOperation.parseFrom(it).path == "/U/0/ACTIVITY/B.BPB" }, any())
            }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `restore propagates folder creation cancellation`() = runTest {
        mockkObject(PolarFileUtils)
        try {
            coEvery { PolarFileUtils.createFolder(any(), any(), any(), any()) } throws CancellationException("cancelled")
            Assert.assertThrows(CancellationException::class.java) {
                runBlocking { PolarBackupManager(mockClient).restoreBackup("id", listOf(restoreFile), mockk()) }
            }
            verify(exactly = 0) { mockClient.write(any(), any()) }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `restore propagates cancellation during verification`() = runTest {
        every { mockClient.write(any(), any()) } returns flow { throw PftpProtocolError("early response") }
        coEvery { mockClient.request(any()) } throws CancellationException("cancelled")
        Assert.assertThrows(CancellationException::class.java) {
            runBlocking { PolarBackupManager(mockClient).restoreBackup("id", listOf(restoreFile), null) }
        }
        verify(exactly = 1) { mockClient.write(any(), any()) }
        coVerify(exactly = 1) { mockClient.request(any()) }
    }

    private fun assertBackupCancellation(backupLine: String?, cancelledPath: String) {
        val requests = mutableListOf<String>()
        val sys = PbPFtpDirectory.newBuilder().apply {
            if (backupLine != null) addEntries(PbPFtpEntry.newBuilder().setName("BACKUP.TXT").setSize(1))
        }.build().toByteArray()
        coEvery { mockClient.request(any()) } answers {
            val path = PftpRequest.PbPFtpOperation.parseFrom(firstArg<ByteArray>()).path
            requests.add(path)
            when (path) {
                "/SYS/" -> readback(sys)
                "/SYS/BACKUP.TXT" -> readback(backupLine!!.toByteArray())
                cancelledPath -> throw CancellationException("cancelled")
                else -> throw AssertionError("Unexpected request: $path")
            }
        }
        Assert.assertThrows(CancellationException::class.java) {
            runBlocking { PolarBackupManager(mockClient).backupDevice() }
        }
        Assert.assertEquals(if (backupLine == null) 2 else 3, requests.size)
        Assert.assertEquals(cancelledPath, requests.last())
    }

    @Test
    fun `backup propagates cancellation reading file`() {
        assertBackupCancellation(null, "/U/0/S/PHYSDATA.BPB")
    }

    @Test
    fun `backup propagates cancellation reading folder`() {
        assertBackupCancellation("/SYS/BT/", "/SYS/BT/")
    }

    @Test
    fun `backup propagates cancellation reading wildcard directories`() {
        assertBackupCancellation("/OTHER/*/SETTINGS/", "/OTHER/")
    }

    @Test
    fun `restore accepts interrupted write only when readback matches`() = runTest {
        every { mockClient.write(any(), any()) } returns flow { throw PftpProtocolError("early response") }
        coEvery { mockClient.request(any()) } answers {
            val operation = PftpRequest.PbPFtpOperation.parseFrom(firstArg<ByteArray>())
            Assert.assertEquals(PftpRequest.PbPFtpOperation.Command.GET, operation.command)
            Assert.assertEquals("/U/0/SLEEP/SCHIST.BPB", operation.path)
            readback(restoreFile.data)
        }

        PolarBackupManager(mockClient).restoreBackup("id", listOf(restoreFile), null)

        verify(exactly = 1) { mockClient.write(any(), any()) }
        coVerify(exactly = 1) { mockClient.request(any()) }
    }

    @Test
    fun `restore retries with a fresh stream and verifies successful retry`() = runTest {
        var writes = 0
        every { mockClient.write(any(), any()) } answers {
            val stream = secondArg<java.io.ByteArrayInputStream>()
            flow {
                Assert.assertArrayEquals(restoreFile.data, stream.readBytes())
                if (writes++ == 0) throw PftpProtocolError("early response")
                emit(3L)
            }
        }
        coEvery { mockClient.request(any()) } returnsMany listOf(readback(byteArrayOf(1)), readback(restoreFile.data))

        PolarBackupManager(mockClient).restoreBackup("id", listOf(restoreFile), null)

        verify(exactly = 2) { mockClient.write(any(), any()) }
        coVerify(exactly = 2) { mockClient.request(any()) }
    }

    @Test
    fun `restore rejects truncated retry without retrying indefinitely`() = runTest {
        every { mockClient.write(any(), any()) } returnsMany listOf(
            flow { throw PftpProtocolError("early response") }, flowOf(3L)
        )
        coEvery { mockClient.request(any()) } returns readback(byteArrayOf(1))

        val error = Assert.assertThrows(Exception::class.java) {
            runBlocking { PolarBackupManager(mockClient).restoreBackup("id", listOf(restoreFile), null) }
        }

        Assert.assertTrue(error.message!!.contains("SCHIST.BPB"))
        verify(exactly = 2) { mockClient.write(any(), any()) }
        coVerify(exactly = 2) { mockClient.request(any()) }
    }

    @Test
    fun `restore fails after two interruptions when readback is unavailable`() = runTest {
        every { mockClient.write(any(), any()) } returns flow { throw PftpProtocolError("early response") }
        coEvery { mockClient.request(any()) } throws PftpResponseError("missing", 103)

        Assert.assertThrows(Exception::class.java) {
            runBlocking { PolarBackupManager(mockClient).restoreBackup("id", listOf(restoreFile), null) }
        }
        verify(exactly = 2) { mockClient.write(any(), any()) }
        coVerify(exactly = 2) { mockClient.request(any()) }
    }

    @Test
    fun `restore preserves device errors and still attempts remaining files`() = runTest {
        every { mockClient.write(any(), any()) } returnsMany listOf(
            flow { throw PftpResponseError("device error", 103) }, flowOf(3L)
        )
        val error = Assert.assertThrows(Exception::class.java) {
            runBlocking { PolarBackupManager(mockClient).restoreBackup("id", listOf(restoreFile, restoreFile), null) }
        }
        Assert.assertTrue(error.message!!.contains("103"))
        Assert.assertTrue(error.cause!!.cause is PftpResponseError)
        verify(exactly = 2) { mockClient.write(any(), any()) }
        coVerify(exactly = 0) { mockClient.request(any()) }
    }

    @Test
    fun `restore propagates cancellation without retrying or continuing`() = runTest {
        every { mockClient.write(any(), any()) } returns flow { throw CancellationException("cancelled") }
        Assert.assertThrows(CancellationException::class.java) {
            runBlocking { PolarBackupManager(mockClient).restoreBackup("id", listOf(restoreFile, restoreFile), null) }
        }
        verify(exactly = 1) { mockClient.write(any(), any()) }
        coVerify(exactly = 0) { mockClient.request(any()) }
    }

    @Test
    fun `backupDevice() should read and backup files`() = runTest {
        // Arrange
        val backupManager = PolarBackupManager(mockClient)

        val mockBackupFileContent = ByteArrayOutputStream().apply {
            write(("/SYS/BT/\n" +
                    "/U/*/USERID.BPB\n" +
                    "/RANDOM/FILE.TXT").toByteArray())
        }

        val builder = PbPFtpDirectory.newBuilder()
            .addAllEntries(
                listOf(
                    PbPFtpEntry.newBuilder().setName("BACKUP.TXT").setSize(1234).build(),
                    PbPFtpEntry.newBuilder().setName("BT/").setSize(1234).build(),
                )
            )

        val mockDirectoryContent = ByteArrayOutputStream().apply {
            builder.build().writeTo(this)
        }

        coEvery { mockClient.request(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                .setPath("/SYS/")
                .build().toByteArray()
        )} returns mockDirectoryContent

        coEvery { mockClient.request(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                .setPath("/SYS/BACKUP.TXT")
                .build().toByteArray()
        )} returns mockBackupFileContent

        coEvery { mockClient.request(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                .setPath("/SYS/BT/")
                .build().toByteArray()
        )} returns ByteArrayOutputStream()

        coEvery { mockClient.request(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                .setPath("/U/0/USERID.BPB")
                .build().toByteArray()
        )} returns ByteArrayOutputStream()

        coEvery { mockClient.request(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                .setPath("/RANDOM/FILE.TXT")
                .build().toByteArray()
        )} returns ByteArrayOutputStream()

        // Default backup files
        coEvery { mockClient.request(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                .setPath("/U/0/S/PHYSDATA.BPB")
                .build().toByteArray()
        )} returns ByteArrayOutputStream()

        coEvery { mockClient.request(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                .setPath("/U/0/S/UDEVSET.BPB")
                .build().toByteArray()
        )} returns ByteArrayOutputStream()

        coEvery { mockClient.request(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                .setPath("/U/0/S/PREFS.BPB")
                .build().toByteArray()
        )} returns ByteArrayOutputStream()

        // Act
        backupManager.backupDevice()

        // Assert
        coVerify {
            mockClient.request(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                    .setPath("/SYS/")
                    .build().toByteArray()
            )
            mockClient.request(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                    .setPath("/SYS/BACKUP.TXT")
                    .build().toByteArray()
            )
            mockClient.request(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                    .setPath("/SYS/BT/")
                    .build().toByteArray()
            )
            mockClient.request(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                    .setPath("/U/0/USERID.BPB")
                    .build().toByteArray()
            )
            mockClient.request(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                    .setPath("/RANDOM/FILE.TXT")
                    .build().toByteArray()
            )
            // Default files
            mockClient.request(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                    .setPath("/U/0/S/PHYSDATA.BPB")
                    .build().toByteArray()
            )
            mockClient.request(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                    .setPath("/U/0/S/UDEVSET.BPB")
                    .build().toByteArray()
            )
            mockClient.request(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.GET)
                    .setPath("/U/0/S/PREFS.BPB")
                    .build().toByteArray()
            )
        }
        confirmVerified(mockClient)
    }

    @Test
    fun `restoreBackup() should restore files`() = runTest {
        // Arrange
        val backupManager = PolarBackupManager(mockClient)

        val mockFileData = listOf(
            BackupFileData(byteArrayOf(), "/SYS/BT/", "BTDEV.BPB"),
            BackupFileData(byteArrayOf(), "/SYS/BT/", "SVSTATUS.BPB"),
            BackupFileData(byteArrayOf(), "/RANDOM/", "FILE.TXT")
        )

        coEvery { mockClient.write(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.PUT)
                .setPath("/SYS/BT/BTDEV.BPB").build().toByteArray(),
            any()
        )} returns flowOf(0L)

        coEvery { mockClient.write(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.PUT)
                .setPath("/SYS/BT/SVSTATUS.BPB").build().toByteArray(),
            any()
        )} returns flowOf(0L)

        coEvery { mockClient.write(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.PUT)
                .setPath("/RANDOM/FILE.TXT").build().toByteArray(),
            any()
        )} returns flowOf(0L)

        // Act
        backupManager.restoreBackup("testIdentifier", mockFileData, null)

        // Assert
        coVerify {
            mockClient.write(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.PUT)
                    .setPath("/SYS/BT/BTDEV.BPB")
                    .build().toByteArray(), any()
            )
            mockClient.write(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.PUT)
                    .setPath("/SYS/BT/SVSTATUS.BPB")
                    .build().toByteArray(), any()
            )
            mockClient.write(
                PftpRequest.PbPFtpOperation.newBuilder()
                    .setCommand(PftpRequest.PbPFtpOperation.Command.PUT)
                    .setPath("/RANDOM/FILE.TXT")
                    .build().toByteArray(), any()
            )
        }
        confirmVerified(mockClient)
    }

    @Test
    fun `restoreBackup() should create folders for paths under user root`() = runTest {
        // Arrange
        val backupManager = PolarBackupManager(mockClient)
        val mockListener = mockk<BleDeviceListener>()

        val mockFileData = listOf(
            BackupFileData(byteArrayOf(), "/U/0/S/", "PHYSDATA.BPB")
        )

        mockkObject(PolarFileUtils)
        coJustRun { PolarFileUtils.createFolder(any(), any(), any(), any()) }

        coEvery { mockClient.write(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.PUT)
                .setPath("/U/0/S/PHYSDATA.BPB").build().toByteArray(),
            any()
        )} returns flowOf(0L)

        try {
            // Act
            backupManager.restoreBackup("testIdentifier", mockFileData, mockListener)

            // Assert: both /U/0/ and /U/0/S/ should be created (paths under ARABICA_USER_ROOT_FOLDER)
            coVerify(exactly = 1) { PolarFileUtils.createFolder("testIdentifier", "/U/0/", mockListener, any()) }
            coVerify(exactly = 1) { PolarFileUtils.createFolder("testIdentifier", "/U/0/S/", mockListener, any()) }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `restoreBackup() should skip folder creation when listener is null`() = runTest {
        // Arrange
        val backupManager = PolarBackupManager(mockClient)

        val mockFileData = listOf(
            BackupFileData(byteArrayOf(), "/U/0/S/", "PHYSDATA.BPB")
        )

        mockkObject(PolarFileUtils)
        coJustRun { PolarFileUtils.createFolder(any(), any(), any(), any()) }

        coEvery { mockClient.write(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.PUT)
                .setPath("/U/0/S/PHYSDATA.BPB").build().toByteArray(),
            any()
        )} returns flowOf(0L)

        try {
            // Act
            backupManager.restoreBackup("testIdentifier", mockFileData, null)

            // Assert: no folder creation when listener is null
            coVerify(exactly = 0) { PolarFileUtils.createFolder(any(), any(), any(), any()) }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `restoreBackup() should create folders for each file in user directory`() = runTest {
        // Arrange
        val backupManager = PolarBackupManager(mockClient)
        val mockListener = mockk<BleDeviceListener>()

        // Two files in the same /U/0/S/ directory — folder creation is per-file
        val mockFileData = listOf(
            BackupFileData(byteArrayOf(), "/U/0/S/", "PHYSDATA.BPB"),
            BackupFileData(byteArrayOf(), "/U/0/S/", "UDEVSET.BPB")
        )

        mockkObject(PolarFileUtils)
        coJustRun { PolarFileUtils.createFolder(any(), any(), any(), any()) }

        coEvery { mockClient.write(any(), any()) } returns flowOf(0L)

        try {
            // Act
            backupManager.restoreBackup("testIdentifier", mockFileData, mockListener)

            // Assert: /U/0/ and /U/0/S/ are each created once per file (2 times total each)
            coVerify(exactly = 2) { PolarFileUtils.createFolder("testIdentifier", "/U/0/", mockListener, any()) }
            coVerify(exactly = 2) { PolarFileUtils.createFolder("testIdentifier", "/U/0/S/", mockListener, any()) }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }

    @Test
    fun `restoreBackup() should not create folders for paths outside user root`() = runTest {
        // Arrange
        val backupManager = PolarBackupManager(mockClient)
        val mockListener = mockk<BleDeviceListener>()

        val mockFileData = listOf(
            BackupFileData(byteArrayOf(), "/SYS/BT/", "BTDEV.BPB")
        )

        mockkObject(PolarFileUtils)
        coJustRun { PolarFileUtils.createFolder(any(), any(), any(), any()) }

        coEvery { mockClient.write(
            PftpRequest.PbPFtpOperation.newBuilder()
                .setCommand(PftpRequest.PbPFtpOperation.Command.PUT)
                .setPath("/SYS/BT/BTDEV.BPB").build().toByteArray(),
            any()
        )} returns flowOf(0L)

        try {
            // Act
            backupManager.restoreBackup("testIdentifier", mockFileData, mockListener)

            // Assert: no folder creation for paths outside /U/0/
            coVerify(exactly = 0) { PolarFileUtils.createFolder(any(), any(), any(), any()) }
        } finally {
            unmockkObject(PolarFileUtils)
        }
    }
}
