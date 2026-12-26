package com.patchself.codexmacro.bluetooth

import java.util.ArrayDeque
import org.junit.Assert.*
import org.junit.Test

class HidStreamingInterlockTest {
    @Test fun overlappingNativePressRejectsMicUntilActualReleaseAndDrain() {
        val interlock = HidStreamingInterlock()
        interlock.nativeAction("AG", 1, 1)
        interlock.nativeAction("AG", 2, 1)
        assertFalse(interlock.canBegin(true,false))
        interlock.nativeAction("AG", 1, 0)
        assertFalse(interlock.canBegin(true,false))
        interlock.nativeAction("AG", 2, 0)
        assertFalse(interlock.canBegin(true,true))
        assertTrue(interlock.canBegin(true,false))
        interlock.nativeAction("ENC_CW", null, 2)
        assertTrue(interlock.canBegin(true,false))
        assertFalse(interlock.canBegin(false,false))
    }
    @Test fun resetDropsOldConnectionOwnership() {
        val interlock = HidStreamingInterlock()
        interlock.nativeAction("ENC", null, 1)
        assertFalse(interlock.canBegin(true,false))
        interlock.reset()
        assertTrue(interlock.canBegin(true,false))
    }
    @Test fun hostRepliesAreNotBlockedByTextBacklogOrPacing() {
        val queue = HidStreamingQueue<Int>()
        val controls = ArrayDeque<Int>()
        (1..6145).forEach(queue::add)
        controls.add(99_999)
        assertEquals(HidStreamingQueue.Choice.Ready(99_999),queue.poll(controls,10,30))
        assertEquals(HidStreamingQueue.Choice.Wait(20),queue.poll(controls,10,30))
        assertEquals(HidStreamingQueue.Choice.Ready(1),queue.poll(controls,30,30))
        controls.add(99_998)
        assertEquals(HidStreamingQueue.Choice.Ready(99_998),queue.poll(controls,31,60))
        assertEquals(HidStreamingQueue.Choice.Wait(29),queue.poll(controls,31,60))
        assertEquals(HidStreamingQueue.Choice.Ready(2),queue.poll(controls,60,60))
        queue.clear()
        assertEquals(HidStreamingQueue.Choice.Empty,queue.poll(controls,60,100))
    }

    @Test fun rejectedDownConsumesOnlyItsOwnCrossReadyRelease() {
        val g=HidStreamingInterlock()
        assertFalse(g.admitNative("AG",1,1,blocked=true))
        assertFalse(g.admitNative("AG",1,0,blocked=false))
        assertTrue(g.admitNative("AG",1,1,blocked=false))
        g.nativeAction("AG",1,1)
        assertFalse(g.canBegin(true,false))
        assertTrue(g.admitNative("AG",1,0,blocked=false))
        g.nativeAction("AG",1,0)
        assertTrue(g.canBegin(true,false))
        assertFalse(g.admitNative("AG",2,1,blocked=true))
        assertTrue(g.admitNative("AG",1,1,blocked=false))
        assertFalse(g.admitNative("AG",2,0,blocked=false))
        val shortcut=CustomKeyBinding(key=KeyboardKey.Tab,modifiers=0)
        assertFalse(g.admitShortcut(shortcut,true,blocked=true))
        assertFalse(g.admitShortcut(shortcut,false,blocked=false))
        assertTrue(g.admitShortcut(shortcut,true,blocked=false))
        assertTrue(g.admitShortcut(shortcut,false,blocked=false))
    }
}
