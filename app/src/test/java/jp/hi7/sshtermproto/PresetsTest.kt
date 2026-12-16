package jp.hi7.sshtermproto

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Pins connection presets and the last connection (v2.1.0 behaviour). */
@RunWith(RobolectricTestRunner::class)
class PresetsTest {

    private lateinit var ctx: Context

    @Before fun setUp() { ctx = RuntimeEnvironment.getApplication() }

    private fun prefs() = ctx.getSharedPreferences("ssh_presets", Context.MODE_PRIVATE)

    @Test fun emptyAtFirst() {
        assertEquals(emptyList<Preset>(), Presets.loadAll(ctx))
        assertNull(Presets.getLastPresetName(ctx))
        assertNull(Presets.loadLastConnection(ctx))
    }

    @Test fun saveAndLoadKeepsOrder() {
        val a = Preset("pi", "pi.local", 22, "hi7")
        val b = Preset("vps", "203.0.113.5", 2222, "root")
        Presets.upsert(ctx, a)
        Presets.upsert(ctx, b)
        assertEquals(listOf(a, b), Presets.loadAll(ctx))
    }

    @Test fun sameNameOverwritesInPlace() {
        Presets.upsert(ctx, Preset("pi", "old", 22, "u"))
        Presets.upsert(ctx, Preset("vps", "v", 22, "u"))
        Presets.upsert(ctx, Preset("pi", "new", 2022, "w"))
        assertEquals(
            listOf(Preset("pi", "new", 2022, "w"), Preset("vps", "v", 22, "u")),
            Presets.loadAll(ctx),
        )
    }

    @Test fun deletingTheLastSelectedPresetClearsTheSelection() {
        Presets.upsert(ctx, Preset("pi", "h", 22, "u"))
        Presets.upsert(ctx, Preset("vps", "h", 22, "u"))
        Presets.setLastPresetName(ctx, "pi")
        Presets.delete(ctx, "vps")
        assertEquals("pi", Presets.getLastPresetName(ctx))
        Presets.delete(ctx, "pi")
        assertNull(Presets.getLastPresetName(ctx))
        assertEquals(emptyList<Preset>(), Presets.loadAll(ctx))
    }

    @Test fun corruptJsonGivesAnEmptyListInsteadOfCrashing() {
        for (raw in listOf("not json", "{}", "[{\"name\":\"x\"}]", "[1,2]")) {
            prefs().edit().putString("list", raw).commit()
            assertEquals("raw=$raw", emptyList<Preset>(), Presets.loadAll(ctx))
        }
    }

    @Test fun listWrittenByV210IsRead() {
        prefs().edit()
            .putString("list", """[{"name":"pi","host":"pi.local","port":22,"user":"hi7"}]""")
            .putString("last_preset_name", "pi")
            .commit()
        assertEquals(listOf(Preset("pi", "pi.local", 22, "hi7")), Presets.loadAll(ctx))
        assertEquals("pi", Presets.getLastPresetName(ctx))
    }

    @Test fun portRange() {
        assertFalse(Presets.isValidPort(0))
        assertTrue(Presets.isValidPort(1))
        assertTrue(Presets.isValidPort(65535))
        assertFalse(Presets.isValidPort(65536))
        assertFalse(Presets.isValidPort(-1))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidPortIsNotSaved() {
        Presets.upsert(ctx, Preset("bad", "h", 0, "u"))
    }

    @Test fun lastConnectionRoundTrips() {
        Presets.saveLastConnection(ctx, "pi.local", 2222, "hi7")
        assertEquals(Preset("", "pi.local", 2222, "hi7"), Presets.loadLastConnection(ctx))
        Presets.saveLastConnection(ctx, "other", 22, "u")
        assertEquals(Preset("", "other", 22, "u"), Presets.loadLastConnection(ctx))
    }

    @Test fun noPasswordIsEverStored() {
        Presets.upsert(ctx, Preset("pi", "pi.local", 22, "hi7"))
        Presets.setLastPresetName(ctx, "pi")
        Presets.saveLastConnection(ctx, "pi.local", 22, "hi7")
        val all = prefs().all
        assertEquals(setOf("list", "last_preset_name", "last_host", "last_port", "last_user"), all.keys)
        assertTrue(all.keys.none { it.contains("pass", ignoreCase = true) })
        assertFalse(all.getValue("list").toString().contains("pass", ignoreCase = true))
    }
}
