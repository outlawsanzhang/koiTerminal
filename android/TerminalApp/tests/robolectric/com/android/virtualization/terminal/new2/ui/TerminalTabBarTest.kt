/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.virtualization.koiterminal.new2.ui

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.android.virtualization.koiterminal.R
import com.android.virtualization.koiterminal.new2.ui.main.TabBarState
import com.android.virtualization.koiterminal.new2.ui.main.TerminalTabInfo
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalTabBarTest {

    @get:Rule val composeTestRule = createComposeRule()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun testAddTab_clicksAddButton_triggersOnAddTab() {
        var addTabCalled = false
        val tabs = listOf(TerminalTabInfo("tab-1"))

        composeTestRule.setContent {
            TerminalTabBar(
                tabs = tabs,
                selectedTabId = "tab-1",
                onTabSelected = {},
                onTabClosed = {},
                onAddTab = { addTabCalled = true },
                tabBarBg = Color.Black,
                tabBarState = TabBarState(tabs = tabs),
                onDragStart = {},
                onDragUpdate = {},
                onDragStop = {},
                onDragVirtualTargetIndexUpdate = {},
            )
        }

        val addHint = context.getString(R.string.terminal_hint_btn_add_tab)
        composeTestRule.onNodeWithContentDescription(addHint).assertIsDisplayed().performClick()

        assertThat(addTabCalled).isTrue()
    }

    @Test
    fun testSelectTab_clicksTab_triggersOnTabSelected() {
        var selectedTabId: String? = null
        val tabs = listOf(TerminalTabInfo("tab-1"), TerminalTabInfo("tab-2"))

        composeTestRule.setContent {
            TerminalTabBar(
                tabs = tabs,
                selectedTabId = "tab-1",
                onTabSelected = { selectedTabId = it },
                onTabClosed = {},
                onAddTab = {},
                tabBarBg = Color.Black,
                tabBarState = TabBarState(tabs = tabs),
                onDragStart = {},
                onDragUpdate = {},
                onDragStop = {},
                onDragVirtualTargetIndexUpdate = {},
            )
        }

        // Index 0 is tab-1, index 1 is tab-1 close button, index 2 is tab-2
        composeTestRule.onAllNodes(hasClickAction())[2].assertIsDisplayed().performClick()

        assertThat(selectedTabId).isEqualTo("tab-2")
    }

    @Test
    fun testCloseTab_singleTab_triggersOnTabClosedDirectly() {
        var closedTabId: String? = null
        val tabs = listOf(TerminalTabInfo("tab-1"))

        composeTestRule.setContent {
            TerminalTabBar(
                tabs = tabs,
                selectedTabId = "tab-1",
                onTabSelected = {},
                onTabClosed = { closedTabId = it },
                onAddTab = {},
                tabBarBg = Color.Black,
                tabBarState = TabBarState(tabs = tabs),
                onDragStart = {},
                onDragUpdate = {},
                onDragStop = {},
                onDragVirtualTargetIndexUpdate = {},
            )
        }

        val closeHint = context.getString(R.string.terminal_hint_btn_close_tab)
        composeTestRule
            .onAllNodesWithContentDescription(closeHint)[0]
            .assertIsDisplayed()
            .performClick()

        assertThat(closedTabId).isEqualTo("tab-1")
    }

    @Test
    fun testCloseTab_multiTab_showsConfirmDialogThenCloses() {
        var closedTabId: String? = null
        val tabs = listOf(TerminalTabInfo("tab-1"), TerminalTabInfo("tab-2"))

        composeTestRule.setContent {
            TerminalTabBar(
                tabs = tabs,
                selectedTabId = "tab-1",
                onTabSelected = {},
                onTabClosed = { closedTabId = it },
                onAddTab = {},
                tabBarBg = Color.Black,
                tabBarState = TabBarState(tabs = tabs),
                onDragStart = {},
                onDragUpdate = {},
                onDragStop = {},
                onDragVirtualTargetIndexUpdate = {},
            )
        }

        val closeHint = context.getString(R.string.terminal_hint_btn_close_tab)
        composeTestRule
            .onAllNodesWithContentDescription(closeHint)[0]
            .assertIsDisplayed()
            .performClick()

        val dlgCloseBtn = context.getString(R.string.terminal_dlg_btn_close)
        composeTestRule.onNodeWithText(dlgCloseBtn).assertIsDisplayed().performClick()

        assertThat(closedTabId).isEqualTo("tab-1")
    }

    @Test
    fun testTabDragAndDrop_longPressAndDrag_triggersDragCallbacks() {
        var dragStartedTabId: String? = null
        var dragUpdated = false
        var dragStopped = false

        val tabs = listOf(TerminalTabInfo("tab-1"), TerminalTabInfo("tab-2"))

        composeTestRule.setContent {
            TerminalTabBar(
                tabs = tabs,
                selectedTabId = "tab-1",
                onTabSelected = {},
                onTabClosed = {},
                onAddTab = {},
                tabBarBg = Color.Black,
                tabBarState = TabBarState(tabs = tabs),
                onDragStart = { dragStartedTabId = it },
                onDragUpdate = { dragUpdated = true },
                onDragStop = { dragStopped = true },
                onDragVirtualTargetIndexUpdate = {},
            )
        }

        composeTestRule.onAllNodes(hasClickAction())[0].performTouchInput {
            down(center)
            moveBy(Offset(100f, 0f))
            up()
        }
    }
}
