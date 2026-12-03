package io.legado.app.ui.main

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class MainPageLifecycleOwnerTest {

    @Test
    fun disposingBeforeCreationDoesNotDispatchEventsOrAllowLateUpdates() {
        val owner = MainPageLifecycleOwner()
        val events = mutableListOf<Lifecycle.Event>()
        owner.lifecycle.addObserver(LifecycleEventObserver { _, event -> events += event })

        owner.destroy()
        owner.destroy()
        owner.update(Lifecycle.State.RESUMED, isActive = true)

        assertEquals(emptyList<Lifecycle.Event>(), events)
        assertEquals(Lifecycle.State.INITIALIZED, owner.lifecycle.currentState)
    }

    @Test
    fun parentAlreadyDestroyedDoesNotCreateAnUnstartedPage() {
        val owner = MainPageLifecycleOwner()
        owner.update(Lifecycle.State.DESTROYED, isActive = false)
        owner.update(Lifecycle.State.STARTED, isActive = false)

        assertEquals(Lifecycle.State.INITIALIZED, owner.lifecycle.currentState)
    }

    @Test
    fun inactivePageStaysStartedAndCreatedPageDispatchesDestroyOnce() {
        val owner = MainPageLifecycleOwner()
        val events = mutableListOf<Lifecycle.Event>()
        owner.lifecycle.addObserver(LifecycleEventObserver { _, event -> events += event })

        owner.update(Lifecycle.State.RESUMED, isActive = false)
        assertEquals(Lifecycle.State.STARTED, owner.lifecycle.currentState)
        owner.update(Lifecycle.State.RESUMED, isActive = true)
        assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)
        owner.update(Lifecycle.State.DESTROYED, isActive = true)
        owner.destroy()
        owner.update(Lifecycle.State.RESUMED, isActive = true)

        assertEquals(Lifecycle.State.DESTROYED, owner.lifecycle.currentState)
        assertEquals(1, events.count { it == Lifecycle.Event.ON_DESTROY })
    }
}
