package com.skycatslab.angelika

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGptVoiceEndPhraseTest {
    @Test
    fun matchesOnlyTheFullStandaloneCommand() {
        assertTrue(ChatGptVoiceEndPhrase.matches("Джарвис, заверши разговор!"))
        assertTrue(ChatGptVoiceEndPhrase.matches("  ДЖАРВИС   СТОП "))
        assertTrue(ChatGptVoiceEndPhrase.matches("Джарвис, стоп!"))
        for (phrase in listOf(
            "Джарвис", "стоп", "заверши разговор", "Джарвис, не стоп", "Повтори Джарвис стоп",
            "Повтори: Джарвис, заверши разговор", "Джарвис, заверши разговор позже",
            "Джарвис, не заверши разговор", "Джарвис, заверши разговора"
        )) {
            assertFalse(phrase, ChatGptVoiceEndPhrase.matches(phrase))
        }
    }

    @Test
    fun identifiesQuotationBeforeASeparatePhrase() {
        assertTrue(ChatGptVoiceEndPhrase.introducesQuotation("Прочитай текст в кавычках"))
        assertTrue(ChatGptVoiceEndPhrase.introducesQuotation("Повтори эту фразу"))
        assertFalse(ChatGptVoiceEndPhrase.introducesQuotation("Сколько будет два плюс два"))
    }
}
