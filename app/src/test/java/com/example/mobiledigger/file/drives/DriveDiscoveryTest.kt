package com.example.mobiledigger.file.drives

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class DriveDiscoveryTest {
    @Test fun oneMachineWithTwoAddressesBecomesOneDevice() {
        val named = FoundDevice(listOf("10.0.0.2"), name = "NAS", smb = true, smbId = "g", announced = true)
        val bare = FoundDevice(listOf("10.0.0.9"), smb = true, smbId = "g", server = FoundServer("10.0.0.9:8080", true))
        listOf(listOf(named, bare), listOf(bare, named)).forEach { order ->
            val one = order.fold(emptyList<FoundDevice>()) { l, d -> DriveScanner.merge(l, d) }.single()
            assertEquals("NAS", one.name)
            assertEquals("10.0.0.2", one.host)
            assertNotNull(one.server)
        }
        assertEquals(2, DriveScanner.merge(listOf(named), FoundDevice(listOf("10.0.0.3"), smb = true, smbId = "h")).size)
    }

    @Test fun sambaIdHoldsTheName() {
        assertEquals("ACER", SmbShares.nameIn("72656361-0000-0000-0000-000000000000"))
        assertEquals(null, SmbShares.nameIn("47e041ab-4465-3059-b266-5627f80fc66a"))
    }

    @Test fun garbledShareListIsAReadableError() {
        assertTrue(runCatching { SmbShares.parse(ByteArray(20) { 0x7F }) }.exceptionOrNull() is DriveException)
        assertEquals(emptyList<String>(), SmbShares.parse(ByteArray(40)))
    }

    /** Real network; skipped unless DRIVE_TEST_HOST / DRIVE_TEST_USER / DRIVE_TEST_PASS are set. */
    @Test fun realNetwork() {
        val host = System.getenv("DRIVE_TEST_HOST"); assumeTrue(host != null)
        val user = System.getenv("DRIVE_TEST_USER")!!; val pass = System.getenv("DRIVE_TEST_PASS")!!
        val t = System.currentTimeMillis()
        val s = DriveScanner(null)
        runBlocking { s.scan() }
        println("scan ${System.currentTimeMillis() - t} ms"); s.state.value.devices.forEach { println(it) }
        println("shares " + SmbShares.list(host!!, user, pass))
        println("guest: " + runCatching { SmbShares.list(host, "", "") }.exceptionOrNull())
        println("dead: " + runCatching { SmbShares.list("192.168.1.129", "", "") }.exceptionOrNull())

        val drive = NetworkDrive(name = "t", type = DriveType.MOBILEDIGGER, address = "$host:8080", password = pass)
        val c = MobileDiggerServerClient(drive)
        val all = c.list("")
        println("top: ${all.size} folders")
        println("no password: " + runCatching { MobileDiggerServerClient(drive.copy(password = "")).list("") }.exceptionOrNull())
        println("dead: " + runCatching { MobileDiggerServerClient(drive.copy(address = "192.168.1.129:8080")).list("") }.exceptionOrNull())
        println("write: " + MobileDiggerServerClient(drive.copy(writeShare = "music", writeUser = user, writePassword = pass)).writeLocation())
        println("write wrong: " + runCatching { MobileDiggerServerClient(drive.copy(writeShare = "Temporar", writeUser = user, writePassword = pass)).writeLocation() }.exceptionOrNull())
        // First track anywhere: list, then a ranged read
        fun first(p: String): RemoteEntry? { val l = c.list(p); return l.firstOrNull { !it.isDir } ?: l.filter { it.isDir }.firstNotNullOfOrNull { first(it.path) } }
        val f = first("")!!
        c.open(f.path, 1000).use { assertEquals(f.size, it.totalSize); assertTrue(it.input.read(ByteArray(4096)) > 0) }
        println("ranged read ok, ${f.size} bytes")
    }
}
