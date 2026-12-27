package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class RemoteResumeTest {
    @Test fun enabledBackgroundSessionCanResumeWithoutScreen() {
        assertTrue(canResumeRemote(true,true,false))
    }
    @Test fun stopOrOptOutPreventsAutomaticResume() {
        assertFalse(canResumeRemote(false,true,false))
        assertFalse(canResumeRemote(true,false,false))
    }
    @Test fun neverCreateASecondSessionWhileEditorIsOpen() {
        assertFalse(canResumeRemote(true,true,true))
    }
}
