package app.marmalade.tts.util

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job

/**
 * Cancel this ViewModel's scope and wait for its coroutines to end. Call it
 * before a test that leaves real installer work running returns (#178): that
 * work ends on an IO thread by resuming the VM through Main, and once
 * [MainDispatcherRule] has reset Main the resume throws, failing whichever
 * test runs next with UncaughtExceptionsBeforeTest.
 */
suspend fun ViewModel.cancelAndJoinScope() = viewModelScope.coroutineContext.job.cancelAndJoin()
