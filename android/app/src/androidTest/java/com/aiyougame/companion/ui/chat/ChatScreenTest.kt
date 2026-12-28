package com.aiyougame.companion.ui.chat

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aiyougame.companion.speech.VoiceRecognitionManager
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real screen content, triggered without an account, a microphone or a running model. */
@RunWith(AndroidJUnit4::class)
class ChatScreenTest {
    @get:Rule val compose = createComposeRule()
    private val actions = mutableListOf<String>()

    private fun render(voice: VoiceRecognitionManager.State = VoiceRecognitionManager.State.Idle) {
        compose.setContent {
            var draft by remember { mutableStateOf("") }
            ChatScreenContent(
                uiState = ChatViewModel.UiState(usingMock = true),
                snackbar = remember { SnackbarHostState() },
                inputText = draft,
                voiceState = voice,
                onInputChanged = { draft = it },
                onSend = { actions.add(draft) },
                onPickImage = { actions.add("image") },
                onVoiceClick = { actions.add("voice") },
                onVoiceCancel = { actions.add("cancel") },
                onNavigateToProfile = { actions.add("profile") },
                onNavigateToSettings = { actions.add("settings") },
                onNavigateToPurchase = { actions.add("purchase") },
                onNavigateToCharacterSelect = { actions.add("characters") },
                onBack = { actions.add("back") },
            )
        }
    }

    @Test fun chatScreen_displaysTopAppBar_withAllFourIcons() {
        render()
        for (label in listOf("返回", "选择角色", "购买角色", "设置", "个人资料")) {
            compose.onNodeWithContentDescription(label).assertIsDisplayed()
        }
        compose.onNodeWithText("模拟回复").assertIsDisplayed()
    }

    private fun verifyClick(description: String, action: String) {
        render()
        compose.onNodeWithContentDescription(description).performClick()
        compose.runOnIdle { assertEquals(listOf(action), actions) }
    }

    @Test fun chatScreen_backIcon_callsOnBack() = verifyClick("返回", "back")
    @Test fun chatScreen_characterSelectIcon_callsOnNavigateToCharacterSelect() = verifyClick("选择角色", "characters")
    @Test fun chatScreen_purchaseIcon_callsOnNavigateToPurchase() = verifyClick("购买角色", "purchase")
    @Test fun chatScreen_settingsIcon_callsOnNavigateToSettings() = verifyClick("设置", "settings")
    @Test fun avatarOpensProfile() = verifyClick("个人资料", "profile")

    @Test fun onlyNonEmptyDraftsCanBeSent() {
        render()
        compose.onNodeWithText("发送").assertIsNotEnabled()
        compose.onNodeWithText("跟顾晨说些什么吧...").performTextInput("hello")
        compose.onNodeWithText("发送").performClick()
        compose.runOnIdle { assertEquals(listOf("hello"), actions) }
    }

    @Test fun recognitionCanBeCancelled() {
        render(VoiceRecognitionManager.State.Recognizing())
        compose.onNodeWithContentDescription("取消语音识别").performClick()
        compose.runOnIdle { assertEquals(listOf("cancel"), actions) }
    }
}
