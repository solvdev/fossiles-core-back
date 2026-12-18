package com.fossiles.fossilescorebackend.application.service.whatsapp;

import java.util.Locale;
import java.util.Set;

/**
 * Público de un producto para las reglas de venta cruzada: DAMA, CABALLERO, UNISEX, o NIÑO/NIÑA cuando es cincho de niño
 * (el cincho de niño guarda CABALLERO = niño y DAMA = niña). Un producto sin público se considera compatible con todos.
 */
final class WaAudience {

    /** Públicos que se pueden elegir en una regla («Para quién»). */
    static final Set<String> RULE_VALUES = Set.of("DAMA", "CABALLERO", "NIÑO", "NIÑA");

    /** Cincho de niño sin dama/caballero: es de niños, sin saber si niño o niña. */
    static final String KIDS = "NIÑOS";

    private WaAudience() {
    }

    /** Público efectivo del producto; null si no está clasificado. */
    static String of(String audienceCategory, boolean kids) {
        String a = audienceCategory == null ? "" : audienceCategory.trim().toUpperCase(Locale.ROOT);
        if (a.isEmpty() && !kids) {
            return null;
        }
        if (kids) {
            return switch (a) {
                case "CABALLERO" -> "NIÑO";
                case "DAMA" -> "NIÑA";
                default -> KIDS;
            };
        }
        return a;
    }

    /** ¿Se puede ofrecer algo de público {@code b} a quien compró algo de público {@code a}? */
    static boolean compatible(String a, String b) {
        if (a == null || b == null || "UNISEX".equals(a) || "UNISEX".equals(b)) {
            return true;
        }
        if (isKids(a) != isKids(b)) {
            return false; // lo de niño nunca se cruza con lo de adulto
        }
        return a.equals(b) || KIDS.equals(a) || KIDS.equals(b);
    }

    private static boolean isKids(String audience) {
        return "NIÑO".equals(audience) || "NIÑA".equals(audience) || KIDS.equals(audience);
    }

    /** Nombre para mostrar en mensajes y pantallas. */
    static String label(String audience) {
        if (audience == null) {
            return "sin público";
        }
        return switch (audience) {
            case "DAMA" -> "Dama";
            case "CABALLERO" -> "Caballero";
            case "NIÑO" -> "Niño";
            case "NIÑA" -> "Niña";
            case "NIÑOS" -> "Niños";
            case "UNISEX" -> "Unisex";
            default -> audience;
        };
    }
}
