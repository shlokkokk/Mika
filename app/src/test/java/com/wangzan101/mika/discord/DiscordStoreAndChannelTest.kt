package com.wangzan101.mika.discord

import com.wangzan101.mika.core.cap.discord.DiscordApi
import com.wangzan101.mika.core.cap.discord.DiscordMessage
import com.wangzan101.mika.core.cap.discord.DiscordReferencedMessage
import com.wangzan101.mika.core.cap.discord.DiscordUser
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

class DiscordStoreAndChannelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val passthroughCipher = object : DiscordStore.Cipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }

    private fun sampleAccount() = DiscordAccount(
        botToken = "token",
        botUserId = "bot1",
        botUsername = "mika_bot",
        botDisplayName = "Mika",
        applicationId = "app1",
        ownerUserId = "owner1",
        ownerUsername = "alice",
        dmChannelId = "dm1",
        enabled = true,
    )

    @Test fun storePersistsAccountUnlockGrantAndDeduplicatesMessages() {
        val dir = tmp.newFolder()
        val store = DiscordStore(dir, passthroughCipher)
        assertNull(store.current())
        assertFalse(store.canUnlock(ChannelPeer(DiscordChannel.ID, "owner1", "dm1")))

        store.saveAccount(sampleAccount())
        assertTrue(store.isOwner("owner1", "dm1"))
        assertFalse(store.isOwner("other", "dm1"))
        assertFalse(store.isOwner("owner1", "other_dm"))

        store.setUnlockAllowed(true)
        assertTrue(store.canUnlock(ChannelPeer(DiscordChannel.ID, "owner1", "dm1")))
        assertFalse(store.canUnlock(ChannelPeer(DiscordChannel.ID, "other", "dm1")))
        assertFalse(store.canUnlock(ChannelPeer("wechat", "owner1", "dm1")))

        assertFalse(store.isProcessed("m1"))
        store.markProcessed("m1")
        assertTrue(store.isProcessed("m1"))

        val reloaded = DiscordStore(dir, passthroughCipher)
        assertNotNull(reloaded.current())
        assertTrue(reloaded.canUnlock(ChannelPeer(DiscordChannel.ID, "owner1", "dm1")))
        assertTrue(reloaded.isProcessed("m1"))
    }

    @Test fun channelFiltersNonOwnerAndRoutesQuotedAndStopMessages() = runTest {
        val dir = tmp.newFolder()
        val store = DiscordStore(dir, passthroughCipher).apply { saveAccount(sampleAccount()) }
        val images = object : DiscordImages {
            override suspend fun saveIncoming(message: DiscordMessage, peer: ChannelPeer, maxBytes: Long) = emptyList<SavedDiscordImage>()
            override suspend fun verify(peer: ChannelPeer, image: Delivery.Image) = false
            override suspend fun read(peer: ChannelPeer, image: Delivery.Image) = ByteArray(0)
        }
        val channel = DiscordChannel(DiscordApi(), store, images, { 1024L }, { "failed" })
        val received = mutableListOf<ChannelInput>()
        val sink = ChannelInputSink { received += it }

        // Ignore other user
        channel.handleIncoming(
            DiscordMessage("m1", "dm1", null, DiscordUser("stranger", "bob"), "hello"),
            sink,
        )
        // Ignore guild message even from owner
        channel.handleIncoming(
            DiscordMessage("m2", "dm1", "guild1", DiscordUser("owner1", "alice"), "hello"),
            sink,
        )
        // Ignore pairing command
        channel.handleIncoming(
            DiscordMessage("m3", "dm1", null, DiscordUser("owner1", "alice"), "!pair ABC123"),
            sink,
        )
        assertTrue(received.isEmpty())

        // Accept owner DM with quote
        channel.handleIncoming(
            DiscordMessage(
                id = "m4",
                channelId = "dm1",
                guildId = null,
                author = DiscordUser("owner1", "alice"),
                content = "summarize this",
                referencedMessage = DiscordReferencedMessage("m0", "old text"),
            ),
            sink,
        )
        // Duplicate m4 ignored
        channel.handleIncoming(
            DiscordMessage("m4", "dm1", null, DiscordUser("owner1", "alice"), "summarize this"),
            sink,
        )
        // Stop command forwarded
        channel.handleIncoming(
            DiscordMessage("m5", "dm1", null, DiscordUser("owner1", "alice"), "/stop"),
            sink,
        )

        assertEquals(2, received.size)
        val first = received[0] as ChannelInput.Text
        assertEquals("> old text\n\nsummarize this", first.text)
        assertEquals("/stop", (received[1] as ChannelInput.Text).text)
    }
}
