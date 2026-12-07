package com.fossiles.fossilescorebackend.application.service.whatsapp;

/**
 * Normaliza teléfonos al formato que pide Meta: solo dígitos con código de país, sin «+».
 * Guatemala: 8 dígitos locales → 502XXXXXXXX.
 */
public final class WaPhone {

    private WaPhone() {
    }

    /** Devuelve null si no parece un celular válido. */
    public static String normalize(String raw) {
        if (raw == null || WaSocialClient.isSocial(raw)) {
            return null; // «fb:…» / «ig:…» es el id de Messenger o Instagram, nunca un celular
        }
        // Si traen dos números ("5555-1234 / 4444-1234") se usa el primero.
        String first = raw.split("[/;,]")[0];
        String digits = first.replaceAll("\\D", "");
        if (digits.startsWith("00")) {
            digits = digits.substring(2);
        }
        if (digits.length() == 8) {
            digits = "502" + digits;
        }
        if (digits.length() < 10 || digits.length() > 15) {
            return null;
        }
        return digits;
    }

    /** 50255551234 → +502 5555 1234 (solo para mostrar). */
    public static String pretty(String normalized) {
        if (normalized == null) {
            return "";
        }
        if (WaSocialClient.isSocial(normalized)) {
            return WaSocialClient.label(normalized);
        }
        if (normalized.startsWith("502") && normalized.length() == 11) {
            return "+502 " + normalized.substring(3, 7) + " " + normalized.substring(7);
        }
        return "+" + normalized;
    }
}
