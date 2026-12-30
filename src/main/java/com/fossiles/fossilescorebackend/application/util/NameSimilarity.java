package com.fossiles.fossilescorebackend.application.util;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Parecido entre dos nombres (0 a 1) por trigramas, sin acentos ni mayúsculas. Para sugerir, nunca para decidir. */
public final class NameSimilarity {

    private NameSimilarity() {
    }

    public static String normalize(String value) {
        String noAccents = Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "");
        return noAccents.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", " ").trim();
    }

    /** Coeficiente de Dice sobre trigramas de cada palabra: «OLVAN» y «OLBAN» se parecen, «JADE» y «JEFF» no. */
    public static double score(String a, String b) {
        Set<String> left = trigrams(normalize(a));
        Set<String> right = trigrams(normalize(b));
        if (left.isEmpty() || right.isEmpty()) {
            return 0;
        }
        int shared = 0;
        for (String gram : left) {
            if (right.contains(gram)) {
                shared++;
            }
        }
        return 2.0 * shared / (left.size() + right.size());
    }

    private static Set<String> trigrams(String normalized) {
        Set<String> grams = new HashSet<>();
        if (normalized.isEmpty()) {
            return grams;
        }
        for (String word : normalized.split(" ")) {
            String padded = "  " + word + " ";
            for (int i = 0; i + 3 <= padded.length(); i++) {
                grams.add(padded.substring(i, i + 3));
            }
        }
        return grams;
    }
}
