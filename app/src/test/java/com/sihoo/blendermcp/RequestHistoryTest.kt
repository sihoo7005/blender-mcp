package com.sihoo.blendermcp

import org.junit.Assert.*
import org.junit.Test

class RequestHistoryTest {
    @Test fun moreThan256RequestsDoNotEndSession(){
        val seen=RequestHistory()
        repeat(10000){i->
            val now=i*100L
            assertTrue(seen.reserve(i.toString(),now+40000,now))
            seen.complete(i.toString(),"done")
        }
        assertEquals("done",seen["9999"])
        assertNull(seen["9700"])
        assertTrue(seen.containsKey("9700"))
        assertFalse(seen.reserve("9700",1039900,999900))
    }
    @Test fun overloadKeepsLiveRequestsAndReclaimsOnlyExpiredIds(){
        val seen=RequestHistory(2,1)
        assertTrue(seen.reserve("a",100,0))
        assertTrue(seen.reserve("b",200,0))
        seen.complete("a","done")
        assertFalse(seen.reserve("c",200,99))
        assertTrue(seen.reserve("c",200,100))
        assertTrue(seen.containsKey("b"))
        assertFalse(seen.containsKey("a"))
        seen.clear()
        assertFalse(seen.containsKey("b"))
    }
}
