package com.longerlsx.storyapp.feature.bookshelf

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BookshelfEntryCopyTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun emptyShelfOffersOneSearchAndASeparateLocalImport() {
        val actions = mutableListOf<String>()
        composeRule.setContent {
            BookshelfScreen(
                books = emptyList(),
                onImportTxt = { actions += "import" },
                onOpenSourceEntry = { actions += "search" },
                onOpenBook = { actions += it },
            )
        }
        composeRule.onAllNodesWithText("搜书").assertCountEquals(1)
        composeRule.onNodeWithText("搜书").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("导入 TXT").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(listOf("search", "import"), actions) }
    }
}
