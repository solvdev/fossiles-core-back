package com.fossiles.fossilescorebackend.application.service.whatsapp;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Candado de precios del bot: la IA a veces escribe un precio de memoria («Billetera Anika, Q 385» cuando cuesta
 * Q 495). Antes de mandar la respuesta, cada «Q ###» tiene que salir de algo que la IA vio (herramientas de este turno,
 * instrucciones, conversación) o ser el precio de un producto que la respuesta nombra; también vale la suma de dos de
 * esos (producto + envío). Si un precio no cuadra y la respuesta nombra un solo producto, se cambia por el precio real.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class WaPriceGuard {

    /** «Q 495», «Q495.00», «Q 1,250.50». */
    static final Pattern AMOUNT = Pattern.compile("Q\\s?(\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.(\\d{1,2}))?");

    private static final long CACHE_MS = 5 * 60_000;

    private final JdbcTemplate jdbc;

    private volatile List<Product> catalog = List.of();
    private volatile long loadedAt;

    record Product(String name, String key, BigDecimal price, BigDecimal discounted) {
    }

    record Check(String text, List<String> unknown) {
        boolean ok() {
            return unknown.isEmpty();
        }
    }

    /**
     * Revisa los precios de la respuesta. {@code seen} son los textos que la IA tuvo a la vista en este turno
     * (instrucciones, conversación y resultados de herramientas).
     */
    Check check(String reply, Collection<String> seen) {
        if (reply == null || reply.isBlank()) {
            return new Check(reply, List.of());
        }
        Matcher m = AMOUNT.matcher(reply);
        if (!m.find()) {
            return new Check(reply, List.of());
        }
        Set<BigDecimal> allowed = new HashSet<>();
        for (String s : seen) {
            allowed.addAll(amounts(s));
        }
        List<Product> found = productsIn(reply);
        Map<String, Set<BigDecimal>> pricesByName = new LinkedHashMap<>();
        for (Product p : found) {
            Set<BigDecimal> prices = pricesByName.computeIfAbsent(p.key(), k -> new HashSet<>());
            prices.add(p.discounted() != null ? p.discounted() : p.price());
            allowed.add(p.price());
            if (p.discounted() != null) {
                allowed.add(p.discounted());
            }
        }
        // Solo se corrige solo si la respuesta nombra un producto y ese nombre tiene un único precio.
        BigDecimal onlyPrice = pricesByName.size() == 1 && pricesByName.values().iterator().next().size() == 1
                ? pricesByName.values().iterator().next().iterator().next() : null;
        String onlyName = onlyPrice != null ? found.get(0).name() : null;
        List<BigDecimal> base = new ArrayList<>(allowed);
        for (int i = 0; i < base.size(); i++) {
            for (int j = i; j < base.size(); j++) {
                allowed.add(base.get(i).add(base.get(j)));
            }
        }

        StringBuilder out = new StringBuilder();
        List<String> unknown = new ArrayList<>();
        m.reset();
        int last = 0;
        while (m.find()) {
            BigDecimal value = parse(m);
            out.append(reply, last, m.start());
            last = m.end();
            if (value == null || allowed.contains(value)) {
                out.append(m.group());
                continue;
            }
            if (onlyPrice != null) {
                // Un solo producto en la respuesta: el precio que corresponde es el suyo.
                log.warn("Chatbot: precio corregido en la respuesta: {} → {} ({})", m.group(), onlyPrice, onlyName);
                out.append(format(m.group(), onlyPrice));
                continue;
            }
            unknown.add(m.group());
            out.append(m.group());
        }
        out.append(reply.substring(last));
        return new Check(out.toString(), unknown);
    }

    static Set<BigDecimal> amounts(String text) {
        Set<BigDecimal> out = new HashSet<>();
        if (text == null) {
            return out;
        }
        Matcher m = AMOUNT.matcher(text);
        while (m.find()) {
            BigDecimal v = parse(m);
            if (v != null) {
                out.add(v);
            }
        }
        return out;
    }

    private static BigDecimal parse(Matcher m) {
        try {
            String whole = m.group(1).replace(",", "");
            String cents = m.group(2) == null ? "00" : (m.group(2) + "0").substring(0, 2);
            return new BigDecimal(whole + "." + cents).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** Respeta cómo lo escribió la IA: «Q 385» → «Q 495», «Q385.00» → «Q495.00». */
    static String format(String original, BigDecimal value) {
        String space = original.length() > 1 && original.charAt(1) == ' ' ? " " : "";
        boolean cents = original.contains(".");
        String number = cents ? value.setScale(2, RoundingMode.HALF_UP).toPlainString()
                : value.setScale(0, RoundingMode.HALF_UP).toPlainString();
        if (!cents && value.stripTrailingZeros().scale() > 0) {
            number = value.setScale(2, RoundingMode.HALF_UP).toPlainString();
        }
        return "Q" + space + number;
    }

    /** Productos cuyo nombre aparece en el texto; si uno contiene a otro («Billetera Anika Mini»), queda el más largo. */
    List<Product> productsIn(String text) {
        String norm = " " + normalize(text) + " ";
        List<Product> found = new ArrayList<>();
        for (Product p : catalog()) {
            if (p.key().length() >= 5 && norm.contains(" " + p.key() + " ")) {
                found.add(p);
            }
        }
        found.removeIf(a -> found.stream().anyMatch(b -> b != a && b.key().length() > a.key().length()
                && (" " + b.key() + " ").contains(" " + a.key() + " ")));
        return found;
    }

    /** Último recurso: quita de la respuesta los precios que no se pudieron comprobar. */
    static String dropAmounts(String text, Collection<String> amounts) {
        String out = text;
        for (String a : amounts) {
            out = out.replace(", " + a, "").replace(" " + a, "").replace(a, "");
        }
        return out.replaceAll(" {2,}", " ").replaceAll(" ([,.!?])", "$1").trim();
    }

    private List<Product> catalog() {
        if (System.currentTimeMillis() - loadedAt > CACHE_MS) {
            List<Product> list = new ArrayList<>();
            for (Map<String, Object> r : jdbc.queryForList("SELECT name, sale_price, discounted_price FROM product "
                    + "WHERE status = 'A' AND COALESCE(sale_price, 0) > 0")) {
                String name = String.valueOf(r.get("name")).replaceAll("\\s+T\\.?\\s*\\d+\\s*$", "").trim();
                BigDecimal discounted = r.get("discounted_price") instanceof BigDecimal d && d.signum() > 0
                        && d.compareTo((BigDecimal) r.get("sale_price")) < 0 ? d.setScale(2, RoundingMode.HALF_UP) : null;
                list.add(new Product(name, normalize(name),
                        ((BigDecimal) r.get("sale_price")).setScale(2, RoundingMode.HALF_UP), discounted));
            }
            catalog = list;
            loadedAt = System.currentTimeMillis();
        }
        return catalog;
    }

    static String normalize(String s) {
        String n = Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return n.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9ñ]+", " ").trim();
    }
}
