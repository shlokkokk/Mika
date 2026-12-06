package com.wangzan101.mika.mcp.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzan101.mika.core.cap.mcp.McpCatalog
import com.wangzan101.mika.core.cap.mcp.McpCopy
import com.wangzan101.mika.core.cap.mcp.McpPreset
import com.wangzan101.mika.core.cap.mcp.McpPresetField
import com.wangzan101.mika.settings.KeyCipher
import com.wangzan101.mika.settings.McpServerConfig
import com.wangzan101.mika.settings.McpServerStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** 服务管理与自定义页面的 UI 冒烟:页面渲染出关键动作,不依赖真实网络。 */
@RunWith(AndroidJUnit4::class)
class McpManageScreenTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    @Test fun manageScreenRendersStatusToolsAndDelete() {
        val store = McpServerStore(tmp.root, TrivialCipher(), OkHttpClient())
        store.add(McpServerConfig(name = "My Server", url = "https://example.com/mcp"))
        val config = store.servers.value.first()
        val connector = McpConnectorState(store, McpCatalog.Empty, CoroutineScope(Dispatchers.Unconfined))
        compose.setContent { McpServerManageScreen(store, connector, config, onEdit = {}, onDeleted = {}, onBack = {}) }
        compose.onNodeWithText("My Server").assertIsDisplayed()
        compose.onNodeWithText("View tools").assertIsDisplayed()
        compose.onNodeWithText("Test now").assertIsDisplayed()
        compose.onNodeWithText("Delete").assertIsDisplayed()
    }

    @Test fun customScreenRendersTitleAndSave() {
        val store = McpServerStore(tmp.root, TrivialCipher(), OkHttpClient())
        compose.setContent { McpCustomServerScreen(store, initial = null, onSaved = {}, onBack = {}) }
        compose.onNodeWithText("Custom server").assertIsDisplayed()
        compose.onNodeWithText("Save").assertIsDisplayed()
    }

    @Test fun singleTokenReplaceDialogMatchesSaveEnablement() {
        val store = McpServerStore(tmp.root, TrivialCipher(), OkHttpClient())
        store.add("My Server", "https://example.com/mcp", "old-token").getOrThrow()
        val config = store.servers.value.first()
        val connector = McpConnectorState(store, McpCatalog.Empty, CoroutineScope(Dispatchers.Unconfined))
        compose.setContent { McpServerManageScreen(store, connector, config, onEdit = {}, onDeleted = {}, onBack = {}) }

        compose.onNodeWithText("Replace credentials").performClick()
        compose.onNodeWithText("Access token").assertIsDisplayed()
        compose.onNodeWithText("Access token (optional)").assertDoesNotExist()
        compose.onNodeWithText("Enter a new credential to replace the current value.").assertIsDisplayed()
        compose.onNodeWithText("Leave a field blank to keep the current value.").assertDoesNotExist()
        compose.onNodeWithText("Save").assertIsNotEnabled()

        compose.onNode(hasSetTextAction()).performTextInput("new-token")
        compose.onNodeWithText("Save").assertIsEnabled()
        compose.onNodeWithText("Save").performClick()
        assertEquals("new-token", store.token(config.id))
    }

    @Test fun multiFieldPresetReplaceDialogKeepsLeaveBlankHintAndPartialSave() {
        val preset = McpPreset(
            id = "dual",
            name = "Dual Key",
            summary = McpCopy(mapOf("en" to "Dual Key")),
            category = "data",
            transport = "streamable-http",
            auth = "fields",
            endpoint = "https://example.com/mcp",
            fields = listOf(
                McpPresetField("api_key", McpCopy(mapOf("en" to "API Key")), secret = true, required = true, target = "header", name = "X-Api-Key"),
                McpPresetField("api_secret", McpCopy(mapOf("en" to "API Secret")), secret = true, required = true, target = "header", name = "X-Api-Secret"),
            ),
            officialSource = "https://example.com/docs",
        )
        val cat = McpCatalog(McpCatalog.CurrentFormatVersion, listOf(preset))
        val store = McpServerStore(tmp.root, TrivialCipher(), OkHttpClient(), catalog = cat)
        val config = store.presetConfig("dual", emptyMap()).getOrThrow()
        store.savePreset(config).getOrThrow()
        val saved = store.servers.value.first()
        store.setSecret(saved.id, "api_key", "old-key")
        store.setSecret(saved.id, "api_secret", "old-secret")
        val connector = McpConnectorState(store, cat, CoroutineScope(Dispatchers.Unconfined))
        compose.setContent { McpServerManageScreen(store, connector, saved, onEdit = {}, onDeleted = {}, onBack = {}) }

        compose.onNodeWithText("Replace credentials").performClick()
        compose.onNodeWithText("API Key").assertIsDisplayed()
        compose.onNodeWithText("API Secret").assertIsDisplayed()
        compose.onNodeWithText("Leave a field blank to keep the current value.").assertIsDisplayed()
        compose.onNodeWithText("Save").assertIsNotEnabled()

        compose.onAllNodes(hasSetTextAction())[0].performTextInput("new-key")
        compose.onNodeWithText("Save").assertIsEnabled()
        compose.onNodeWithText("Save").performClick()
        assertEquals("new-key", store.secret(saved.id, "api_key"))
        assertEquals("old-secret", store.secret(saved.id, "api_secret"))
    }

    private class TrivialCipher : KeyCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
    }
}
