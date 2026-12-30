package eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds

import eu.purse.partnerui.plugins.vaults.purse.creditcard.threeds.LiveChallenges.Interrupted
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** SDK-12707 — which card coordinator ends a Purse 3DS attempt when the host Activity is recreated. */
class LiveChallengesTest {

    @Test
    fun `no marker, or one from another session, ends nothing`() = runBlocking {
        val registry = LiveChallenges()

        assertEquals(Interrupted.NONE, registry.interrupted("s-1", null) { null })
        assertEquals(Interrupted.STALE, registry.interrupted("s-2", null) { "s-1" })
    }

    @Test
    fun `a marker nobody is alive to end concludes here`() = runBlocking {
        val registry = LiveChallenges()

        assertEquals(Interrupted.CONCLUDE, registry.interrupted("s-1", null) { "s-1" })
    }

    @Test
    fun `a cancelled awaiter counts as dead, even if its challenge never resumes`() = runBlocking {
        val registry = LiveChallenges()
        val old = Job()
        registry.register("s-1", old)
        old.cancel() // the old composition went; its challenge() may never come back

        assertNull(registry.liveAwaiter("s-1", null))
        assertEquals(Interrupted.CONCLUDE, registry.interrupted("s-1", null) { "s-1" })
    }

    @Test
    fun `a live awaiter is waited for - it reported, so nothing more`() = runBlocking {
        val registry = LiveChallenges()
        val old = Job()
        registry.register("s-1", old)
        var marker: String? = "s-1"

        val decision = async { registry.interrupted("s-1", null) { marker } }
        yield()
        assertFalse("still waiting on the live coordinator", decision.isCompleted)
        marker = null // the old coordinator ended the attempt and cleared the marker
        registry.unregister("s-1", old)
        old.complete()

        assertEquals(Interrupted.NONE, decision.await())
    }

    @Test
    fun `a live awaiter that dies without reporting hands the end over`() = runBlocking {
        val registry = LiveChallenges()
        val old = Job()
        registry.register("s-1", old)

        val decision = async { registry.interrupted("s-1", null) { "s-1" } }
        yield()
        old.cancel() // cancelled after the new coordinator looked: the marker is still there

        assertEquals(Interrupted.CONCLUDE, decision.await())
    }

    @Test
    fun `a coordinator never waits on itself, and only its own job unregisters`() = runBlocking {
        val registry = LiveChallenges()
        val self = Job()
        val other = Job()
        registry.register("s-1", self)

        assertNull(registry.liveAwaiter("s-1", self))
        registry.unregister("s-1", other)
        assertSame(self, registry.liveAwaiter("s-1", null))
        registry.unregister("s-1", self)
        assertNull(registry.liveAwaiter("s-1", null))
    }
}
