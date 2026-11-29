package app.mjolnir.server

import app.mjolnir.protocol.DeviceKind
import java.io.File
import java.sql.DriverManager
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountStoreTest {
    private val store = Store("jdbc:sqlite::memory:")
    private val t0 = 1_700_000_000_000L
    private val min = 60_000L

    private fun acct(id: String, user: String, display: String = user) = store.createAccount(id, user, display, "h", t0)

    @Test fun createAndReadBack() {
        val a = assertNotNull(acct("a1", "fred", "Fred S"))
        assertEquals("fred", a.username)
        assertEquals("Fred S", a.displayName)
        assertFalse(a.mustChangePin)
        assertEquals(a, store.account("a1"))
        assertEquals(a, store.accountByUsername("FRED"))
        assertTrue(store.usernameTaken("fred"))
        assertNull(acct("a2", "fred"))
    }

    @Test fun displayNameMayNotEqualAnotherUsername() {
        acct("a1", "fred")
        assertNull(acct("a2", "bob", "  FRED "))
        assertNotNull(acct("a2", "bob", "Bob"))
        assertFalse(store.setDisplayName("a2", "Fred"))
        assertEquals("Bob", store.account("a2")!!.displayName)
        assertTrue(store.displayNameClashes("fred", null))
        assertFalse(store.displayNameClashes("fred", "a1"))
    }

    @Test fun twoAccountsMayShareADisplayName() {
        assertNotNull(acct("a1", "fred", "Sam"))
        assertNotNull(acct("a2", "bob", "Sam"))
        assertTrue(store.setDisplayName("a1", "Sam Two"))
        assertTrue(store.setDisplayName("a2", "Sam Two"))
    }

    @Test fun ownDisplayNameMayEqualOwnUsername() {
        acct("a1", "fred", "Fred S")
        assertTrue(store.setDisplayName("a1", "Fred"))
        assertEquals("Fred", store.account("a1")!!.displayName)
        assertFalse(store.setDisplayName("missing", "Whatever"))
    }

    @Test fun setPinAndDevices() {
        acct("a1", "fred")
        store.setPin("a1", "newhash", true)
        assertEquals("newhash", store.account("a1")!!.pinHash)
        assertTrue(store.account("a1")!!.mustChangePin)
        store.setPin("a1", "h3", false)
        assertFalse(store.account("a1")!!.mustChangePin)
        val d = store.createDevice("pc", DeviceKind.PC, "th", t0)
        assertTrue(store.devicesOf("a1").isEmpty())
        store.setDeviceAccount(d.id, "a1")
        assertEquals(listOf(d.id), store.devicesOf("a1").map { it.id })
    }

    @Test fun lockoutAfterFiveDoublesToCap() {
        acct("a1", "fred")
        var now = t0
        val expected = listOf(15, 30, 60, 120, 240, 480, 960, 1440, 1440)
        for (mins in expected) {
            for (i in 1..4) assertNull(store.recordPinFailure("a1", now))
            val until = store.recordPinFailure("a1", now)
            assertEquals(now + mins * min, until)
            assertEquals(until, store.account("a1")!!.lockedUntil)
            assertEquals(0, store.account("a1")!!.failedPins)
            now = until!! + 1
        }
    }

    @Test fun clearPinFailuresResetsCount() {
        acct("a1", "fred")
        repeat(3) { store.recordPinFailure("a1", t0) }
        assertEquals(3, store.account("a1")!!.failedPins)
        store.clearPinFailures("a1")
        assertEquals(0, store.account("a1")!!.failedPins)
    }

    @Test fun lockLevelClearsAfter24hQuiet() {
        acct("a1", "fred")
        repeat(4) { store.recordPinFailure("a1", t0) }
        val first = store.recordPinFailure("a1", t0)!!
        assertEquals(t0 + 15 * min, first)
        // Within 24 h the second lock doubles.
        val t1 = t0 + 23 * 60 * min
        repeat(4) { store.recordPinFailure("a1", t1) }
        assertEquals(t1 + 30 * min, store.recordPinFailure("a1", t1))
        // 24 h after the last lock ended with no lockout the level starts over.
        val t2 = t1 + 30 * min + 24 * 60 * min
        repeat(4) { store.recordPinFailure("a1", t2) }
        assertEquals(t2 + 15 * min, store.recordPinFailure("a1", t2))
    }

    private fun preAccountsDb(): File {
        val dir = createTempDirectory().toFile()
        val db = File(dir, "mjolnir.db")
        DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
            c.createStatement().use {
                it.executeUpdate("CREATE TABLE devices(id TEXT PRIMARY KEY, name TEXT NOT NULL, kind TEXT NOT NULL, token_hash TEXT NOT NULL UNIQUE, push_token TEXT NULL, created_at INTEGER NOT NULL)")
                it.executeUpdate("INSERT INTO devices(id,name,kind,token_hash,created_at) VALUES('old','Old PC','PC','th',5)")
            }
        }
        return db
    }

    @Test fun backupWrittenOnceBeforeMigration() {
        val db = preAccountsDb()
        val backup = File(db.parentFile, "mjolnir.pre-accounts.db")
        assertFalse(backup.exists())
        val s = Store("jdbc:sqlite:$db")
        assertTrue(backup.isFile)
        // The backup holds the old rows and has no accounts table or account_id column.
        DriverManager.getConnection("jdbc:sqlite:$backup").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM devices").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) }
                st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE name='accounts'").use { rs -> rs.next(); assertEquals(0, rs.getInt(1)) }
                st.executeQuery("PRAGMA table_info(devices)").use { rs -> while (rs.next()) assertFalse(rs.getString("name") == "account_id") }
            }
        }
        // The live database was migrated, and no temporary file is left behind.
        assertEquals("old", s.device("old")!!.id)
        assertFalse(File(db.parentFile, "mjolnir.pre-accounts.db.tmp").exists())
    }

    @Test fun existingBackupIsNotRewritten() {
        // Still a pre-accounts database (no accounts table), so the start reaches the exists() guard.
        val db = preAccountsDb()
        val backup = File(db.parentFile, "mjolnir.pre-accounts.db")
        backup.writeText("sentinel")
        val s = Store("jdbc:sqlite:$db")
        assertEquals("sentinel", backup.readText())
        assertEquals("old", s.device("old")!!.id)
    }

    @Test fun leftoverTmpIsDeletedAndBackupRedone() {
        // A start killed mid-backup left a partial .tmp and no backup.
        val db = preAccountsDb()
        val backup = File(db.parentFile, "mjolnir.pre-accounts.db")
        val tmp = File(db.parentFile, "mjolnir.pre-accounts.db.tmp")
        tmp.writeText("partial")
        Store("jdbc:sqlite:$db")
        assertFalse(tmp.exists())
        assertTrue(backup.isFile)
        DriverManager.getConnection("jdbc:sqlite:$backup").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM devices").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) }
            }
        }
    }

    @Test fun freshDatabaseWritesNoBackup() {
        val dir = createTempDirectory().toFile()
        Store("jdbc:sqlite:${File(dir, "mjolnir.db")}")
        assertFalse(File(dir, "mjolnir.pre-accounts.db").exists())
        Store("jdbc:sqlite:${File(dir, "mjolnir.db")}")
        assertFalse(File(dir, "mjolnir.pre-accounts.db").exists())
    }

    @Test fun upgradeFromPreAccountsDbAddsColumns() {
        val db = preAccountsDb()
        Store("jdbc:sqlite:$db")
        val s = Store("jdbc:sqlite:$db") // reopen: migration is idempotent
        assertNotNull(s.createAccount("a1", "fred", "Fred", "h", t0))
        s.setDeviceAccount("old", "a1")
        assertEquals(listOf("old"), s.devicesOf("a1").map { it.id })
        DriverManager.getConnection("jdbc:sqlite:$db").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM sqlite_master WHERE name='devices_account'").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) }
            }
        }
    }

    @Test fun resetPinCommandSetsMustChange() {
        acct("a1", "fred")
        // Locked out (twice, so the doubling level is up too) and part-way to a third lock.
        repeat(5) { store.recordPinFailure("a1", t0) }
        repeat(5) { store.recordPinFailure("a1", t0 + 20 * min) }
        repeat(2) { store.recordPinFailure("a1", t0 + 20 * min) }
        assertTrue(store.account("a1")!!.lockedUntil > t0)
        assertTrue(store.account("a1")!!.lockLevel > 0)
        val hasher = PinHasher(ByteArray(32) { 1 })
        val out = ArrayList<String>()
        assertEquals(0, resetPinCommand(listOf("--reset-pin", "Fred", "120943"), store, hasher) { out += it })
        assertEquals(listOf("PIN reset for fred"), out)
        val a = store.account("a1")!!
        assertTrue(a.mustChangePin)
        assertTrue(hasher.verify("120943", a.pinHash))
        // The owner's reset also lifts the lockout.
        assertEquals(0, a.failedPins)
        assertEquals(0L, a.lockedUntil)
        assertEquals(0, a.lockLevel)

        out.clear()
        assertEquals(1, resetPinCommand(listOf("--reset-pin", "nobody", "120943"), store, hasher) { out += it })
        assertEquals(1, resetPinCommand(listOf("--reset-pin", "fred", "123456"), store, hasher) { out += it }) // weak
        assertEquals(1, resetPinCommand(listOf("--reset-pin", "fred", "12"), store, hasher) { out += it }) // format
        assertEquals(1, resetPinCommand(listOf("--reset-pin", "fred"), store, hasher) { out += it }) // usage
        assertTrue(hasher.verify("120943", store.account("a1")!!.pinHash))
    }

    @Test fun createAccountWithNewDeviceIsOneTransaction() {
        val (a, d) = assertNotNull(store.createAccountWithNewDevice("fred", "Fred", "h", "Pixel", DeviceKind.PHONE, "th1", t0))
        assertEquals(a.id, store.device(d.id)!!.accountId)
        assertNull(store.createAccountWithNewDevice("fred", "Fred", "h", "PC", DeviceKind.PC, "th2", t0))
        assertEquals(1, store.rowCount("devices"))
        // The device insert fails (its token hash is taken): the account is rolled back too, no orphan is left.
        assertFailsWith<java.sql.SQLException> { store.createAccountWithNewDevice("bob", "Bob", "h", "PC", DeviceKind.PC, "th1", t0) }
        assertNull(store.accountByUsername("bob"))
        assertEquals(1, store.rowCount("accounts"))
    }

    @Test fun createAccountAdoptingIsOneTransactionAndRefusesASecondCreate() {
        val old = store.createDevice("Old PC", DeviceKind.PC, "th", t0)
        val a = assertNotNull(store.createAccountAdopting(old.id, "fred", "Fred", "h", "PC", t0))
        assertEquals(old.id, a.id)
        assertEquals(old.id, store.device(old.id)!!.accountId)
        assertEquals("PC", store.device(old.id)!!.name)
        // A double tap with another username: no exception, nothing created.
        assertNull(store.createAccountAdopting(old.id, "bob", "Bob", "h", "PC", t0))
        assertNull(store.accountByUsername("bob"))
        // Not a device, or a guest: nothing created.
        assertNull(store.createAccountAdopting("missing", "carl", "Carl", "h", "PC", t0))
        val guest = store.createDevice("guest", DeviceKind.GUEST, "gth", t0)
        assertNull(store.createAccountAdopting(guest.id, "dora", "Dora", "h", "PC", t0))
        assertEquals(1, store.rowCount("accounts"))
    }
}
