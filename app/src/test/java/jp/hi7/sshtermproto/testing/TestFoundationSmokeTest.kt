package jp.hi7.sshtermproto.testing

import android.content.Context
import jp.hi7.sshtermproto.SshTermApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Checks that Robolectric and the coroutine test helpers are wired up. */
@RunWith(RobolectricTestRunner::class)
class TestFoundationSmokeTest {

    @get:Rule val main = MainDispatcherRule()

    @Test fun robolectricStartsTheAppAndSharedPreferencesRoundTrip() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue("app class is ${app.javaClass}", app is SshTermApp)

        val prefs = app.getSharedPreferences("smoke", Context.MODE_PRIVATE)
        prefs.edit().putString("k", "v").commit()
        assertEquals("v", app.getSharedPreferences("smoke", Context.MODE_PRIVATE).getString("k", null))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun mainDispatcherRunsUnderTheTestScheduler() = runTest(main.dispatcher) {
        var ran = false
        launch(Dispatchers.Main) { ran = true }
        advanceUntilIdle()
        assertTrue(ran)
    }
}
