package com.fossiles.fossilescorebackend.application.service.whatsapp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class WaChatbotCourtesyTest {

    private static List<AiChatClient.AiMessage> chat(String... turns) {
        List<AiChatClient.AiMessage> out = new ArrayList<>();
        for (String t : turns) {
            out.add(new AiChatClient.AiMessage(t.startsWith("C:") ? "user" : "assistant", t.substring(2).trim()));
        }
        return out;
    }

    @Test
    void primeraCortesiaSiSeContesta() {
        assertFalse(WaChatbotService.courtesyAlreadyAnswered(chat(
                "C: ¿tienen garantía?", "B: Sí, 30 días. Si necesitas más ayuda, ¡aquí estoy! ✨", "C: Gracias")));
    }

    @Test
    void segundaCortesiaYaNo() {
        assertTrue(WaChatbotService.courtesyAlreadyAnswered(chat(
                "C: Gracias", "B: ¡De nada! 😊 Que tengas un excelente día.", "C: Gracias")));
        assertTrue(WaChatbotService.courtesyAlreadyAnswered(chat(
                "C: Gracias", "B: ¡Con mucho gusto! 😊", "C: ok", "C: 👍")));
    }

    @Test
    void igualmenteNuncaPideRespuesta() {
        assertTrue(WaChatbotService.courtesyAlreadyAnswered(chat(
                "C: ¿cuánto cuesta?", "B: Q 345. ¡Que tengas un gran día! ✨", "C: Igualmente")));
        assertTrue(WaChatbotService.courtesyAlreadyAnswered(chat(
                "C: hola", "B: ¡Feliz tarde!", "C: Igualmente, bendiciones 🙏")));
    }

    @Test
    void siElBotPreguntoSeAtiende() {
        assertFalse(WaChatbotService.courtesyAlreadyAnswered(chat(
                "C: Gracias", "B: ¡Con gusto! ¿Confirmo tu pedido?", "C: ok")));
    }

    @Test
    void unaPreguntaNuevaSeAtiende() {
        assertFalse(WaChatbotService.courtesyAlreadyAnswered(chat(
                "C: Gracias", "B: ¡Con mucho gusto! 😊", "C: gracias, y tienen billeteras?")));
        assertFalse(WaChatbotService.courtesyAlreadyAnswered(chat(
                "C: Gracias", "B: ¡Con mucho gusto! 😊", "C: [El cliente envió una foto]")));
        assertFalse(WaChatbotService.courtesyAlreadyAnswered(chat("C: Gracias")));
    }

    @Test
    void stickerYEmojiSueltoNoSeContestan() {
        assertTrue(WaChatbotService.nothingToAnswer(chat(
                "C: la quiero en café", "B: Aquí tienes la Billetera Giorgio en café 👇", "C: [El cliente envió un sticker]")));
        assertTrue(WaChatbotService.nothingToAnswer(chat(
                "C: la quiero en café", "B: Si quieres ver más fotos, ¡dímelo! 😊", "C: 🤯")));
        assertTrue(WaChatbotService.nothingToAnswer(chat(
                "C: hola", "B: ¿Confirmo tu pedido?", "C: [El cliente envió un sticker]")));
        assertTrue(WaChatbotService.nothingToAnswer(chat(
                "C: hola", "B: ¡Con gusto!", "C: [Reaccionó con 👍]")));
    }

    @Test
    void emojiTrasPreguntaOPrimerMensajeSiSeAtiende() {
        assertFalse(WaChatbotService.nothingToAnswer(chat("C: hola", "B: ¿Confirmo tu pedido?", "C: 👍")));
        assertFalse(WaChatbotService.nothingToAnswer(chat("C: [El cliente envió un sticker]")));
        assertFalse(WaChatbotService.nothingToAnswer(chat("C: hola", "B: ¡Con gusto!", "C: 👍\nya hice el depósito")));
        assertFalse(WaChatbotService.nothingToAnswer(chat("C: hola", "B: ¡Con gusto!", "C: [El cliente envió una foto]")));
    }
}
