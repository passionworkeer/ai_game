package com.aiyougame.companion.ui.characters

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aiyougame.companion.BuildConfig
import com.aiyougame.companion.data.model.CharacterDto
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CharacterSelectScreenTest {
    @get:Rule val compose = createComposeRule()
    private val actions = mutableListOf<String>()
    private val owned = CharacterDto("owned-id", "owned-code", "已拥有角色", "示例", 0, null, "", true)
    private val locked = CharacterDto("locked-id", "locked-code", "待购买角色", "示例", 5800, null, "", false)

    private fun render(
        state: CharacterSelectViewModel.UiState =
            CharacterSelectViewModel.UiState.Success(listOf(owned), listOf(locked)),
    ) {
        compose.setContent {
            CharacterSelectContent(
                uiState = state,
                onSelect = { actions.add(it.code) },
                onRetry = { actions.add("retry") },
                onNavigateToPurchase = { actions.add(it) },
                onBack = { actions.add("back") },
            )
        }
    }

    @Test fun characterSelectScreen_displaysTopAppBar_withAllThreeIcons() {
        render()
        for (label in listOf("返回", "购买角色", "进入聊天")) {
            compose.onNodeWithContentDescription(label).assertIsDisplayed()
        }
    }

    @Test fun characterSelectScreen_cartIcon_callsOnNavigateToPurchase() {
        render()
        compose.onNodeWithContentDescription("购买角色").performClick()
        compose.runOnIdle { assertEquals(listOf(locked.id), actions) }
    }

    @Test fun characterSelectScreen_chatIcon_callsOnCharacterSelected() {
        render()
        compose.onNodeWithContentDescription("进入聊天").performClick()
        compose.runOnIdle { assertEquals(listOf(owned.code), actions) }
    }

    @Test fun debugShortcutKeepsTheOriginalDemoCode() {
        render(CharacterSelectViewModel.UiState.Success(emptyList(), listOf(locked.copy(code = "gu_chen"))))
        val shortcut = compose.onNodeWithContentDescription("进入聊天")
        if (BuildConfig.DEBUG) {
            shortcut.performClick()
            compose.runOnIdle { assertEquals(listOf("gu_chen"), actions) }
        } else {
            shortcut.assertIsNotEnabled()
            compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
        }
    }

    @Test fun characterSelectScreen_backIcon_callsOnBack() {
        render()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.runOnIdle { assertEquals(listOf("back"), actions) }
    }

    @Test fun unavailableCatalogDisablesShortcutsAndAllowsRetry() {
        render(CharacterSelectViewModel.UiState.Error("目录不可用"))
        compose.onNodeWithContentDescription("进入聊天").assertIsNotEnabled()
        compose.onNodeWithContentDescription("购买角色").assertIsNotEnabled()
        compose.onNodeWithText("重试").performClick()
        compose.runOnIdle { assertEquals(listOf("retry"), actions) }
    }
}
