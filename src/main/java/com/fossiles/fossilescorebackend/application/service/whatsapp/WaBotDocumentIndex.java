package com.fossiles.fossilescorebackend.application.service.whatsapp;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parte un documento del bot en secciones (cada pregunta con su respuesta) y escoge las que tienen que ver con lo que
 * escribió el cliente. Así un documento de 100 preguntas no viaja completo en cada mensaje: solo las pocas que sirven.
 * Sin estado y sin base de datos, para poder probarlo solo.
 */
final class WaBotDocumentIndex {

    /** Un documento más corto que esto va completo: partirlo no ahorra nada y una habilidad se lee entera. */
    static final int WHOLE_MAX = 3000;
    /** Con menos secciones que esto no vale la pena escoger. */
    static final int MIN_SECTIONS = 4;
    /** Lo más que se copia de una sección. */
    static final int SECTION_MAX = 700;

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+)$");
    private static final Set<String> STOP = Set.of("para", "como", "cual", "cuale", "donde", "cuando", "cuanto", "cuanta",
            "tiene", "tienen", "tengo", "puedo", "puede", "pueden", "quiero", "quisiera", "hola", "buena", "bueno", "dia",
            "tarde", "noche", "gracia", "favor", "este", "esta", "esto", "esa", "ese", "eso", "pero", "porque", "sobre", "uno",
            "una", "algun", "alguna", "algo", "mucho", "mucha", "tambien", "solo", "hacen", "hace", "hay", "que", "los", "las",
            "del", "con", "por", "sus", "son", "mas", "muy", "sin", "les", "nos", "ser", "fue", "han", "the", "mis", "ustede",
            "usted", "ello", "ella", "desde", "hasta", "entre", "todo", "toda", "otro", "otra", "debo", "debe", "seria",
            "estan", "estoy", "manejan", "nuestro", "nuestra", "fossile", "producto", "articulo", "informacion", "info",
            "tal", "asi", "aqui", "alli", "ahi", "vez", "ver", "dar", "dan", "sea", "van", "voy", "ustedes", "me", "mi");

    /** group = título del bloque al que pertenece («Tallas y Medidas de Cinchos»), vacío si no hay. */
    record Section(String group, String heading, String body) {
        String text() {
            String b = body.length() > SECTION_MAX ? body.substring(0, SECTION_MAX) + "…" : body;
            return heading.isEmpty() ? b : b.isEmpty() ? heading : "P: " + heading + "\nR: " + b;
        }
    }

    private WaBotDocumentIndex() {
    }

    /** ¿Este documento se manda por secciones? Si no, va completo. */
    static boolean splittable(String content) {
        return content != null && content.length() > WHOLE_MAX && sections(content).size() >= MIN_SECTIONS;
    }

    /**
     * Secciones del documento: cada título («#», «##»…) abre una. Un título sin texto debajo es el nombre de un bloque
     * y se queda como «group» de las que siguen. Sin títulos (texto de un PDF), cada párrafo es una sección.
     */
    static List<Section> sections(String content) {
        List<Section> out = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return out;
        }
        String[] lines = content.replace("\r", "").split("\n");
        boolean anyHeading = false;
        for (String line : lines) {
            if (HEADING.matcher(line.trim()).matches()) {
                anyHeading = true;
                break;
            }
        }
        if (!anyHeading) {
            for (String paragraph : content.replace("\r", "").split("\n\\s*\n")) {
                String p = paragraph.trim();
                if (!p.isEmpty()) {
                    int cut = p.indexOf('\n');
                    out.add(cut < 0 ? new Section("", "", p) : new Section("", p.substring(0, cut).trim(), p.substring(cut + 1).trim()));
                }
            }
            return out;
        }
        String group = "";
        String heading = null;
        int level = 0;
        StringBuilder body = new StringBuilder();
        for (String raw : lines) {
            Matcher m = HEADING.matcher(raw.trim());
            if (!m.matches()) {
                body.append(raw).append('\n');
                continue;
            }
            String text = body.toString().trim();
            if (heading == null) {
                if (!text.isEmpty()) {
                    out.add(new Section("", "", text));
                }
            } else if (text.isEmpty() && m.group(1).length() > level) {
                // Título sin texto y el que sigue es de un nivel más abajo: es el nombre del bloque.
                group = heading;
            } else {
                out.add(new Section(group, heading, text));
            }
            heading = m.group(2).trim();
            level = m.group(1).length();
            body.setLength(0);
        }
        String text = body.toString().trim();
        if (heading != null && !(text.isEmpty() && out.isEmpty())) {
            out.add(new Section(group, heading, text));
        } else if (heading == null && !text.isEmpty()) {
            out.add(new Section("", "", text));
        }
        return out;
    }

    /** Nombres de los bloques del documento, en orden y sin repetir: le dicen a la IA de qué más hay respuestas. */
    static List<String> groups(List<Section> sections) {
        Set<String> out = new LinkedHashSet<>();
        for (Section s : sections) {
            if (!s.group().isEmpty()) {
                out.add(s.group());
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * Las secciones que más tienen que ver con el texto, de mayor a menor. Una palabra del título pesa el triple que
     * una del cuerpo, y una palabra que sale en casi todas las secciones («cincho») pesa menos que una rara («lluvia»).
     */
    static List<Section> best(List<Section> sections, String query, int max) {
        Set<String> wanted = words(query);
        if (wanted.isEmpty() || sections.isEmpty() || max <= 0) {
            return List.of();
        }
        List<Set<String>> headings = new ArrayList<>();
        List<Set<String>> bodies = new ArrayList<>();
        Map<String, Integer> frequency = new HashMap<>();
        for (Section s : sections) {
            Set<String> h = words(s.heading());
            // El nombre del bloque cuenta como el cuerpo: si pesara como título, todo el bloque le ganaría a la pregunta exacta.
            Set<String> b = words(s.group() + " " + s.body());
            headings.add(h);
            bodies.add(b);
            Set<String> all = new LinkedHashSet<>(h);
            all.addAll(b);
            for (String w : all) {
                frequency.merge(w, 1, Integer::sum);
            }
        }
        record Scored(int index, double score) {
        }
        List<Scored> scored = new ArrayList<>();
        for (int i = 0; i < sections.size(); i++) {
            double score = 0;
            for (String w : wanted) {
                Integer seen = frequency.get(w);
                if (seen == null) {
                    continue;
                }
                double rarity = Math.log(1.0 + (double) sections.size() / seen);
                if (headings.get(i).contains(w)) {
                    score += 3 * rarity;
                } else if (bodies.get(i).contains(w)) {
                    score += rarity;
                }
            }
            if (score > 0) {
                scored.add(new Scored(i, score));
            }
        }
        scored.sort(Comparator.comparingDouble(Scored::score).reversed().thenComparingInt(Scored::index));
        List<Section> out = new ArrayList<>();
        for (Scored s : scored.subList(0, Math.min(max, scored.size()))) {
            out.add(sections.get(s.index()));
        }
        return out;
    }

    /** Palabras útiles: sin tildes, en singular, sin las que no dicen nada («para», «tienen», «hola»). */
    static Set<String> words(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null) {
            return out;
        }
        String plain = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        for (String raw : plain.split("[^a-z0-9]+")) {
            if (raw.length() < 3) {
                continue;
            }
            String w = raw.length() > 4 && raw.endsWith("es") && !raw.endsWith("tes") ? raw.substring(0, raw.length() - 2)
                    : raw.length() > 3 && raw.endsWith("s") ? raw.substring(0, raw.length() - 1) : raw;
            if (w.length() >= 3 && !STOP.contains(w) && !STOP.contains(raw)) {
                out.add(w);
            }
        }
        return out;
    }
}
