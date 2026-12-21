package com.skycatslab.angelika

import org.junit.Assert.*
import org.junit.Test

class UsbAttachmentTest {
    private val gate = UsbAttachment()

    @Test fun laptopRestartWithPowerRequiresAnotherHeartbeat() {
        gate.started()
        assertFalse(gate.eligible(500,true,true,true,true))
        assertFalse(gate.eligible(1500,true,true,true,false))
        assertFalse(gate.eligible(3000,true,true,false,false,100))
        assertFalse(gate.eligible(3500,true,true,false,false,100))
        assertTrue(gate.eligible(8500,true,true,false,false,101))
        gate.started()
        assertFalse(gate.eligible(9000,true,true,false,false,102))
        assertFalse(gate.eligible(13000,true,true,false,false,103))
    }

    @Test fun manualCloseCannotBeUndoneByHeartbeat() {
        gate.started()
        gate.eligible(500,true,true,true,true)
        gate.started()
        assertFalse(gate.eligible(1000,true,true,false,false,10))
        assertFalse(gate.eligible(8000,true,true,false,false,11))
    }

    @Test fun failedSwitchDoesNotLoop() {
        assertTrue(gate.eligible(0,true,true,false,false))
        gate.started()
        assertFalse(gate.eligible(500,false,false,true,false))
        assertFalse(gate.eligible(2600,false,false,true,false))
        gate.leave()
        assertFalse(gate.eligible(5000,true,true,false,false))
        assertFalse(gate.eligible(6000,false,true,false,false))
        assertFalse(gate.eligible(9000,true,true,false,false))
        gate.retry()
        assertTrue(gate.eligible(9200,true,true,false,false))
    }

    @Test fun rearmOnPhysicalDisconnectOrReturnFromBackground() {
        gate.started()
        assertFalse(gate.eligible(1000,false,false,false,false))
        assertFalse(gate.eligible(1500,true,true,false,false))
        assertFalse(gate.eligible(3000,false,false,false,false))
        assertFalse(gate.eligible(4500,false,false,false,false))
        assertTrue(gate.eligible(4800,true,true,false,false))
        gate.started()
        assertFalse(gate.eligible(8000,true,true,true,true))
        gate.leave()
        assertFalse(gate.eligible(9000,true,true,true,false))
        assertTrue(gate.eligible(10000,true,true,false,false))
    }
}
