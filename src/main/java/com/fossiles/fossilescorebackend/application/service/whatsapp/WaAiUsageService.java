package com.fossiles.fossilescorebackend.application.service.whatsapp;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDateTime;

/**
 * Guarda los tokens y el costo estimado de cada llamada a la IA (tabla wa_ai_usage). El costo se calcula al momento
 * con los precios configurados (AI_PRICE_INPUT_PER_M / AI_PRICE_OUTPUT_PER_M, US$ por millón de tokens), así un
 * cambio de modelo después no cambia lo que ya se gastó. Sin precios, queda el costo vacío y solo cuentan los tokens.
 * Nunca falla hacia afuera: si la tabla no existe (script viejo) el bot sigue contestando igual.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaAiUsageService {

    public static final String BOT = "BOT";
    public static final String TEST = "PRUEBA";
    public static final String JUDGE = "JUEZ";
    public static final String FIX = "CORRECCION";

    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;

    public void record(String purpose, Long contactId, AiChatClient.AiResult result) {
        if (result == null || (result.rounds() == 0 && result.inputTokens() == 0)) {
            return; // no llegó a llamar a la IA (falta token, sin mensajes…)
        }
        try {
            jdbc.update("INSERT INTO wa_ai_usage (contact_id, purpose, provider, model, input_tokens, output_tokens, rounds, ok, "
                            + "cost_usd, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    contactId, purpose, result.provider(), result.model(), result.inputTokens(), result.outputTokens(),
                    Math.max(1, result.rounds()), result.ok(), cost(result.inputTokens(), result.outputTokens()),
                    Timestamp.valueOf(LocalDateTime.now()));
        } catch (Exception ex) {
            log.debug("IA: no se pudo guardar el consumo ({}): {}", purpose, ex.getMessage());
        }
    }

    /** Costo en US$ con los precios configurados; null si falta alguno. */
    BigDecimal cost(int inputTokens, int outputTokens) {
        BigDecimal in = price(WaSettingsService.AI_PRICE_INPUT_PER_M);
        BigDecimal out = price(WaSettingsService.AI_PRICE_OUTPUT_PER_M);
        if (in == null || out == null) {
            return null;
        }
        return in.multiply(BigDecimal.valueOf(inputTokens)).add(out.multiply(BigDecimal.valueOf(outputTokens)))
                .divide(MILLION, 6, RoundingMode.HALF_UP);
    }

    private BigDecimal price(String key) {
        String raw = settings.get(key).trim().replace(",", ".").replace("$", "");
        if (raw.isEmpty()) {
            return null;
        }
        try {
            BigDecimal v = new BigDecimal(raw);
            return v.signum() < 0 ? null : v;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
