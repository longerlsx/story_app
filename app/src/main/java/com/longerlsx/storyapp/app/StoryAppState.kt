package com.longerlsx.storyapp.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

@Composable
fun rememberStoryAppState(initialBookId: String? = null): StoryAppState {
    var currentScreen by rememberSaveable {
        mutableStateOf(if (initialBookId == null) AppScreen.BOOKSHELF else AppScreen.READER)
    }
    var selectedBookId by rememberSaveable { mutableStateOf(initialBookId) }
    var readerReturnScreen by rememberSaveable { mutableStateOf(AppScreen.BOOKSHELF) }

    return remember(currentScreen, selectedBookId, readerReturnScreen) {
        StoryAppState(
            currentScreen = currentScreen,
            selectedBookId = selectedBookId,
            readerReturnScreen = readerReturnScreen,
            onOpenSourceEntry = { currentScreen = AppScreen.SOURCE_ENTRY },
            onOpenBookshelf = { currentScreen = AppScreen.BOOKSHELF },
            onOpenReader = { bookId, origin ->
                selectedBookId = bookId
                readerReturnScreen = origin
                currentScreen = AppScreen.READER
            },
            onReturnFromReader = { currentScreen = readerReturnScreen },
        )
    }
}

@Stable
class StoryAppState(
    val currentScreen: AppScreen,
    val selectedBookId: String?,
    val readerReturnScreen: AppScreen,
    private val onOpenSourceEntry: () -> Unit,
    private val onOpenBookshelf: () -> Unit,
    private val onOpenReader: (String, AppScreen) -> Unit,
    private val onReturnFromReader: () -> Unit,
) {
    fun openSourceEntry() = onOpenSourceEntry()
    fun openBookshelf() = onOpenBookshelf()
    fun openReader(bookId: String, origin: AppScreen = AppScreen.BOOKSHELF) = onOpenReader(bookId, origin)
    fun returnFromReader() = onReturnFromReader()
}
