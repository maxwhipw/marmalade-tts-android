package app.marmalade.tts.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Qualifier
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * `Dispatchers.IO`, injected so ViewModel tests can hand in their test
 * dispatcher. A `flowOn(io).stateIn(viewModelScope, WhileSubscribed(…))`
 * fuses: the sharing coroutine itself runs on `io`, so with the real IO its
 * stop timer runs in real time and fires after the test has ended, waking a
 * Main collector once Main is reset (#314: a failure in whichever test ran
 * next).
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class IoDispatcher

@Module
@InstallIn(SingletonComponent::class)
object IoDispatcherModule {

    @Provides
    @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO
}
