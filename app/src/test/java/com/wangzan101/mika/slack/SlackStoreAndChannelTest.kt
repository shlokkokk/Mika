package com.wangzan101.mika.slack

import com.wangzan101.mika.core.cap.slack.SlackApi
import com.wangzan101.mika.core.cap.slack.SlackMessage
import com.wangzan101.mika.core.run.ChannelInput
import com.wangzan101.mika.core.run.ChannelInputSink
import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.Delivery
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SlackStoreAndChannelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val passthroughCipher = object : SlackStore.Cipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }

    private fun sampleAccount() = SlackAccount(
        botToken = "xoxb-test",
        appToken = "xapp-test",
        botUserId = "U_BOT",
        botName = "Mika",
        teamId = "T1",
        teamName = "Acme",
        ownerUserId = "U_OWNER",
        dmChannelId = "D_DM",
        enabled = true,
    )

    @Test fun storePersistsAccountUnlockGrantAndDeduplicatesEvents() {
        val dir = tmp.newFolder()
        val store = SlackStore(dir, passthroughCipher)
        assertNull(store.current())
        assertFalse(store.canUnlock(ChannelPeer(SlackChannel.ID, "U_OWNER", "D_DM")))

        store.saveAccount(sampleAccount())
        assertTrue(store.isOwner("U_OWNER", "D_DM"))
        assertFalse(store.isOwner("U_OTHER", "D_DM"))

        store.setUnlockAllowed(true)
        assertTrue(store.canUnlock(ChannelPeer(SlackChannel.ID, "U_OWNER", "D_DM")))
        assertFalse(store.canUnlock(ChannelPeer(SlackChannel.ID, "U_OTHER", "D_DM")))
        assertFalse(store.canUnlock(ChannelPeer("wechat", "U_OWNER", "D_DM")))

        assertFalse(store.isProcessed("Ev1"))
        store.markProcessed("Ev1")
        assertTrue(store.isProcessed("Ev1"))

        val reloaded = SlackStore(dir, passthroughCipher)
        assertNotNull(reloaded.current())
        assertTrue(reloaded.canUnlock(ChannelPeer(SlackChannel.ID, "U_OWNER", "D_DM")))
        assertTrue(reloaded.isProcessed("Ev1"))
    }

    @Test fun channelFiltersNonOwnerAndRoutesStopAndText() = runTest {
        val dir = tmp.newFolder()
        val store = SlackStore(dir, passthroughCipher).apply { saveAccount(sampleAccount()) }
        val images = object : SlackImages {
            override suspend fun saveIncoming(botToken: String, message: SlackMessage, peer: ChannelPeer, maxBytes: Long) = emptyList<SavedSlackImage>()
            override suspend fun verify(peer: ChannelPeer, image: Delivery.Image) = false
            override suspend fun read(peer: ChannelPeer, image: Delivery.Image) = ByteArray(0)
        }
        val channel = SlackChannel(SlackApi(), store, images, { 1024L }, { "failed" })
        val received = mutableListOf<ChannelInput>()
        val sink = ChannelInputSink { received += it }

        channel.handleIncoming(SlackMessage("e1", "D_DM", "im", "U_OTHER", "T1", "hi"), sink)
        channel.handleIncoming(SlackMessage("e2", "C_CHAN", "channel", "U_OWNER", "T1", "hi"), sink)
        channel.handleIncoming(SlackMessage("e3", "D_DM", "im", "U_OWNER", "T1", "!pair ABC123"), sink)
        assertTrue(received.isEmpty())

        channel.handleIncoming(SlackMessage("e4", "D_DM", "im", "U_OWNER", "T1", "check status"), sink)
        // Duplicate ignored
        channel.handleIncoming(SlackMessage("e4", "D_DM", "im", "U_OWNER", "T1", "check status"), sink)
        channel.handleIncoming(SlackMessage("e5", "D_DM", "im", "U_OWNER", "T1", "/stop"), sink)

        assertEquals(2, received.size)
        assertEquals("check status", (received[0] as ChannelInput.Text).text)
        assertEquals("/stop", (received[1] as ChannelInput.Text).text)
    }
}
