package com.wangzan101.mika.channel

import com.wangzan101.mika.core.run.ChannelPeer
import com.wangzan101.mika.core.run.MemoryOwnerIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChannelGroupPolicyTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun policyDefaultsToFailClosedDmsOnly() {
        val policy = ChannelGroupPolicy()
        assertFalse(policy.allowGroupMentions)
        assertFalse(policy.allowAnyone)
        assertFalse(policy.allowNonOwnerPhoneTasks)
        assertFalse(policy.allowsGroupMessage(isOwner = true))
        assertFalse(policy.allowsGroupMessage(isOwner = false))
    }

    @Test
    fun threeToggleHierarchyEnforcesOwnerChatOnlyAndPhoneTasks() {
        val ownerOnly = ChannelGroupPolicy(allowGroupMentions = true)
        assertTrue(ownerOnly.allowsGroupMessage(isOwner = true))
        assertFalse(ownerOnly.allowsGroupMessage(isOwner = false))
        assertTrue(ownerOnly.allowsPhoneTasks(isOwner = true))

        val anyoneChatOnly = ChannelGroupPolicy(allowGroupMentions = true, allowAnyone = true)
        assertTrue(anyoneChatOnly.allowsGroupMessage(isOwner = false))
        assertTrue(anyoneChatOnly.allowsPhoneTasks(isOwner = true))
        assertFalse(anyoneChatOnly.allowsPhoneTasks(isOwner = false))

        val anyoneWithPhone = ChannelGroupPolicy(
            allowGroupMentions = true,
            allowAnyone = true,
            allowNonOwnerPhoneTasks = true,
        )
        assertTrue(anyoneWithPhone.allowsPhoneTasks(isOwner = false))
    }

    @Test
    fun storeNormalizesDisabledParentToggles() {
        val store = ChannelGroupPolicyStore(tmp.newFile("group_policy.json"))
        store.write(ChannelGroupPolicy(allowGroupMentions = true, allowAnyone = true, allowNonOwnerPhoneTasks = true))
        assertEquals(ChannelGroupPolicy(true, true, true), store.read())

        store.write(ChannelGroupPolicy(allowGroupMentions = true, allowAnyone = false, allowNonOwnerPhoneTasks = true))
        assertEquals(ChannelGroupPolicy(true, false, false), store.read())

        store.write(ChannelGroupPolicy(allowGroupMentions = false, allowAnyone = true, allowNonOwnerPhoneTasks = true))
        assertEquals(ChannelGroupPolicy(), store.read())
    }

    @Test
    fun extractUserIdMentionStripsBotTag() {
        assertEquals("check battery", ChannelGroupMentions.extractUserIdMention("<@12345> check battery", "12345"))
        assertEquals("check battery", ChannelGroupMentions.extractUserIdMention("<@!12345>   check   battery", "12345"))
        assertNull(ChannelGroupMentions.extractUserIdMention("hello everyone", "12345"))
        assertNull(ChannelGroupMentions.extractUserIdMention("<@12345>", "12345"))
    }

    @Test
    fun extractTelegramGroupTextHandlesMentionAndReply() {
        assertEquals("status?", ChannelGroupMentions.extractTelegramGroupText("@Mika_Bot status?", "mika_bot", isReplyToBot = false))
        assertEquals("follow up", ChannelGroupMentions.extractTelegramGroupText("follow up", "mika_bot", isReplyToBot = true))
        assertNull(ChannelGroupMentions.extractTelegramGroupText("random chat", "mika_bot", isReplyToBot = false))
    }

    @Test
    fun groupAwareOwnerIdentityRespectsPolicy() {
        val dmOwners = MemoryOwnerIdentity().apply {
            bind(ChannelPeer("discord", "owner-1", "dm-1"))
        }
        var policy = ChannelGroupPolicy()
        val wrapped = groupAwareOwnerIdentity(dmOwners, { policy }) { "owner-1" }

        val dmPeer = ChannelPeer("discord", "owner-1", "dm-1")
        val ownerGroup = ChannelPeer("discord", "${GROUP_PEER_PREFIX}owner-1", "guild-chan-1")
        val otherGroup = ChannelPeer("discord", "${GROUP_PEER_PREFIX}other-2", "guild-chan-1")

        assertTrue(wrapped.isOwner(dmPeer))
        assertFalse(wrapped.isOwner(ownerGroup))
        assertFalse(wrapped.isOwner(otherGroup))

        policy = ChannelGroupPolicy(allowGroupMentions = true)
        assertTrue(wrapped.isOwner(ownerGroup))
        assertFalse(wrapped.isOwner(otherGroup))

        policy = ChannelGroupPolicy(allowGroupMentions = true, allowAnyone = true)
        assertTrue(wrapped.isOwner(otherGroup))
    }
}
