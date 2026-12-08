package com.skycatslab.angelika

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantVoiceCommandParserTest {
    @Test fun standaloneWakeWordAcceptsCaseAndPunctuation() {
        assertTrue(AssistantVoiceCommandParser.isBareName(" Джарвис! ", "Джарвис"))
        assertTrue(AssistantVoiceCommandParser.isBareName("ДЖАРВИС", "Джарвис"))
    }

    @Test fun mentionsAndOldGreetingDoNotWakeChatGpt() {
        assertFalse(AssistantVoiceCommandParser.isBareName("Позови Джарвис", "Джарвис"))
        assertFalse(AssistantVoiceCommandParser.isBareName("Джарвис активируйся", "Джарвис"))
        assertFalse(AssistantVoiceCommandParser.isBareName("Линда, привет", "Джарвис"))
        assertFalse(AssistantVoiceCommandParser.isAllowedAddressedSpeech("Линда, привет", "Линда"))
    }

    @Test fun changingTheNameChangesTheWakeWord() {
        assertTrue(AssistantVoiceCommandParser.isBareName("Орион", "Орион"))
        assertTrue(AssistantVoiceCommandParser.isBareName("Линда", "Линда"))
        assertFalse(AssistantVoiceCommandParser.isBareName("Джарвис", "Орион"))
    }

    @Test fun jarvisDisplayNameUsesTheRussianWakeWord() {
        assertEquals("Jarvis", AssistantClockSettings().displayName)
        assertEquals("Орион", AssistantClockSettings(name = "Орион").displayName)
        assertTrue(AssistantVoiceCommandParser.isBareName("Джарвис", "Jarvis"))
    }

    @Test fun localCommandsKeepTheirConfiguredName() {
        assertTrue(AssistantVoiceCommandParser.isAllowedAddressedSpeech("Линда, сколько времени", "Линда"))
        assertFalse(AssistantVoiceCommandParser.isAllowedAddressedSpeech("Джарвис, сколько времени", "Линда"))
        assertTrue(AssistantVoiceCommandParser.isAllowedAddressedSpeech("Джарвис, сколько времени", "Джарвис"))
    }
}
