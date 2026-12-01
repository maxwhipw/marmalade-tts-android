package app.marmalade.tts.util

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore

/**
 * Runs [ViewModel.onCleared] the way leaving a screen does: the ViewModel is
 * put in a store through the public provider API, and the store is cleared.
 */
fun ViewModel.clearAsIfScreenLeft() {
    val vm = this
    val store = ViewModelStore()
    ViewModelProvider(
        store,
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = vm as T
        },
    )[vm.javaClass]
    store.clear()
}
