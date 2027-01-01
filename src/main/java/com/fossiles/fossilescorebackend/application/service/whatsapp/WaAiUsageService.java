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
                    Math.max(1, result.rounds()), result.ok(),
                    cost(result.model(), result.inputTokens(), result.outputTokens()),
                    Timestamp.valueOf(LocalDateTime.now()));
        } catch (Exception ex) {
            log.debug("IA: no se pudo guardar el consumo ({}): {}", purpose, ex.getMessage());
        }
    }

    /**
     * Precios de lista de OpenAI en US$ por millón de tokens (entrada, salida), consultados el 2026-12-28 en
     * developers.openai.com/api/docs/pricing. El orden importa: primero los nombres más largos. La entrada se cobra
     * completa (sin el descuento de caché), así que el costo sale un poco arriba de la factura real.
     */
    private static final String[][] LIST_PRICES = {
            {"gpt-4o-mini-transcribe", "3.00", "5.00"},
            {"gpt-4o-transcribe", "6.00", "10.00"},
            {"gpt-4o-mini", "0.15", "0.60"},
            // Consultados el 2026-12-29.
            {"gpt-5.4-mini", "0.75", "4.50"},
            {"gpt-6.1-terra", "1.00", "5.00"},
            {"gpt-6-luna", "0.10", "0.50"},
    };

    private static String[] listPrice(String model) {
        if (model != null) {
            String m = model.trim().toLowerCase();
            for (String[] row : LIST_PRICES) {
                if (m.startsWith(row[0])) {
                    return row;
                }
            }
        }
        return null;
    }

    /** ¿Hay con qué calcular el costo de este modelo? (precios de Configuración o precio de lista). */
    public boolean priced(String model) {
        return listPrice(model) != null || (price(WaSettingsService.AI_PRICE_INPUT_PER_M) != null
                && price(WaSettingsService.AI_PRICE_OUTPUT_PER_M) != null);
    }

    /**
     * Costo en US$. Los modelos de audio van siempre con su precio de lista (cuestan distinto al del chat); los demás,
     * con los precios de Configuración si están puestos y, si no, con el precio de lista. null si no hay ninguno.
     */
    BigDecimal cost(String model, int inputTokens, int outputTokens) {
        String[] list = listPrice(model);
        BigDecimal in = price(WaSettingsService.AI_PRICE_INPUT_PER_M);
        BigDecimal out = price(WaSettingsService.AI_PRICE_OUTPUT_PER_M);
        boolean audio = model != null && model.toLowerCase().contains("transcribe");
        if (list != null && (audio || in == null || out == null)) {
            in = new BigDecimal(list[1]);
            out = new BigDecimal(list[2]);
        }
        if (in == null || out == null) {
            return null;
        }
        return in.multiply(BigDecimal.valueOf(inputTokens)).add(out.multiply(BigDecimal.valueOf(outputTokens)))
                .divide(MILLION, 6, RoundingMode.HALF_UP);
    }

    /** Pone el costo de lista a las llamadas que se guardaron sin precio (lo anterior a tener precios). */
    public void fillMissingCosts() {
        try {
            for (String[] row : LIST_PRICES) {
                jdbc.update("UPDATE wa_ai_usage SET cost_usd = ROUND((input_tokens * ? + output_tokens * ?) / 1000000.0, 6) "
                        + "WHERE cost_usd IS NULL AND LOWER(model) LIKE ?", new BigDecimal(row[1]), new BigDecimal(row[2]),
                        row[0] + "%");
            }
        } catch (Exception ex) {
            log.debug("IA: no se pudo completar el costo de llamadas viejas: {}", ex.getMessage());
        }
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
