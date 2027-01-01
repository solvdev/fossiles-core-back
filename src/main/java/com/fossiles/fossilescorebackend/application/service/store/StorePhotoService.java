package com.fossiles.fossilescorebackend.application.service.store;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductWebEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Fotos por color (wa_product_photo) como las necesita la tienda: agrupadas por color y con el id del color de Core. */
@Service
@RequiredArgsConstructor
public class StorePhotoService {

    private final JdbcTemplate jdbc;

    /** @param id color en Core; null si ese nombre no está en el catálogo de colores (no se puede vender). */
    public record ColorPhotos(Long id, String key, String name, List<String> urls) {
    }

    /** @param reference true = no tiene fotos por color ni generales y se usa la foto de su ficha en Productos. */
    public record ProductPhotos(List<ColorPhotos> colors, List<String> general, boolean reference) {

        /** Colores que muestra la web: los que existen en Core y no se ocultaron en el gestor. */
        public List<ColorPhotos> visible(ProductWebEntity web) {
            Set<String> hidden = hidden(web);
            return colors.stream().filter(c -> c.id() != null && !hidden.contains(c.key())).toList();
        }
    }

    /** Fotos de cada producto pedido (siempre trae entrada, aunque no tenga). La primera de cada color es la portada. */
    public Map<Long, ProductPhotos> load(Collection<Long> productIds) {
        Map<Long, ProductPhotos> out = new HashMap<>();
        for (Long id : productIds) {
            out.put(id, new ProductPhotos(new ArrayList<>(), new ArrayList<>(), false));
        }
        if (out.isEmpty()) {
            return out;
        }
        Map<String, Long> colorIds = new HashMap<>();
        jdbc.query("SELECT id, name FROM colors WHERE name IS NOT NULL ORDER BY id",
                rs -> {
                    colorIds.putIfAbsent(key(rs.getString("name")), rs.getLong("id"));
                });
        Map<Long, Map<String, ColorPhotos>> byColor = new HashMap<>();
        jdbc.query("SELECT product_id, color_name, image_url FROM wa_product_photo WHERE product_id = ANY(?) "
                        + "ORDER BY product_id, sort_order, id",
                rs -> {
                    long productId = rs.getLong("product_id");
                    String color = rs.getString("color_name");
                    String url = rs.getString("image_url");
                    if (color == null || color.isBlank()) {
                        out.get(productId).general().add(url);
                        return;
                    }
                    byColor.computeIfAbsent(productId, k -> new LinkedHashMap<>())
                            .computeIfAbsent(key(color), k -> new ColorPhotos(colorIds.get(k), k, color.trim(), new ArrayList<>()))
                            .urls().add(url);
                }, (Object) out.keySet().toArray(new Long[0]));
        byColor.forEach((id, colors) -> out.get(id).colors().addAll(colors.values()));

        // Sin fotos propias: la de referencia del producto, la misma que manda el bot en ese caso.
        Long[] empty = out.entrySet().stream()
                .filter(e -> e.getValue().colors().isEmpty() && e.getValue().general().isEmpty())
                .map(Map.Entry::getKey).toArray(Long[]::new);
        if (empty.length > 0) {
            jdbc.query("SELECT id, TRIM(image_url) AS image_url FROM product WHERE id = ANY(?) AND LOWER(TRIM(image_url)) LIKE 'https://%'",
                    rs -> {
                        out.put(rs.getLong("id"), new ProductPhotos(List.of(), List.of(rs.getString("image_url")), true));
                    }, (Object) empty);
        }
        return out;
    }

    /** Colores ocultos en la ficha (uno por línea), ya normalizados. */
    static Set<String> hidden(ProductWebEntity web) {
        return web == null || web.getHiddenColors() == null ? Set.of()
                : Arrays.stream(web.getHiddenColors().split("\n")).map(StorePhotoService::key).filter(k -> !k.isEmpty())
                        .collect(Collectors.toSet());
    }

    static String joinHidden(List<String> names) {
        String joined = names == null ? "" : names.stream().filter(Objects::nonNull).map(StorePhotoService::key)
                .filter(k -> !k.isEmpty()).distinct().sorted().collect(Collectors.joining("\n"));
        return joined.isEmpty() ? null : joined;
    }

    /** «Café / Negro» y «CAFE/NEGRO» son el mismo color. */
    static String key(String name) {
        return name == null ? "" : Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .toUpperCase(Locale.ROOT).replaceAll("\\s*/\\s*", "/").replaceAll("\\s+", " ").trim();
    }
}
