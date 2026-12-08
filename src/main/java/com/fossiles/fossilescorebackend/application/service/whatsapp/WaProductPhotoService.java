package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fotos por color de cada producto (tabla wa_product_photo). Marketing las va subiendo poco a poco; el bot las usa
 * cuando el cliente pide ver los colores de un producto. Lo que no tenga foto de su color usa la foto de referencia
 * del producto (product.image_url).
 */
@Service
@RequiredArgsConstructor
public class WaProductPhotoService {

    static final int MAX_PER_PRODUCT = 40;

    private final JdbcTemplate jdbc;
    private final WaAccessGuard guard;

    public boolean ready() {
        try {
            return Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'wa_product_photo')",
                    Boolean.class));
        } catch (Exception ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ pantalla

    /** Producto con su foto de referencia, los colores en que se fabrica y las fotos cargadas por color. */
    public Map<String, Object> detail(long productId, List<String> colors) throws BusinessException {
        guard.assertCanView();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT p.id, p.code, p.name, p.sale_price, p.image_url, "
                + "COALESCE(c.name, '') AS category FROM product p LEFT JOIN product_category c ON c.id = p.category_id "
                + "WHERE p.id = ?", productId);
        if (rows.isEmpty()) {
            throw new BusinessException("No existe el producto.");
        }
        Map<String, Object> out = new LinkedHashMap<>(rows.get(0));
        out.put("colors", colors);
        out.put("photos", ready() ? photosOf(List.of(productId)) : List.of());
        out.put("ready", ready());
        return out;
    }

    /** Productos que ya tienen fotos por color, para ver el avance. */
    public List<Map<String, Object>> summary() throws BusinessException {
        guard.assertCanView();
        if (!ready()) {
            return List.of();
        }
        return jdbc.queryForList("SELECT p.id, p.code, p.name, COUNT(*) AS photos, "
                + "COUNT(DISTINCT LOWER(ph.color_name)) AS colors, MAX(ph.created_at) AS last_at "
                + "FROM wa_product_photo ph JOIN product p ON p.id = ph.product_id "
                + "GROUP BY p.id, p.code, p.name ORDER BY MAX(ph.created_at) DESC LIMIT 200");
    }

    public Map<String, Object> add(Map<String, Object> in) throws BusinessException {
        guard.assertCanEdit();
        if (!ready()) {
            throw new BusinessException("Falta correr el script de WhatsApp (tabla wa_product_photo).");
        }
        Long productId = in.get("productId") instanceof Number n ? n.longValue() : null;
        String url = in.get("imageUrl") == null ? "" : in.get("imageUrl").toString().trim();
        String color = in.get("colorName") == null ? null : in.get("colorName").toString().trim();
        if (productId == null) {
            throw new BusinessException("Elige el producto.");
        }
        if (!url.matches("(?i)https://\\S+")) {
            throw new BusinessException("La foto necesita un enlace público que empiece con https://");
        }
        if (url.length() > 1000) {
            throw new BusinessException("El enlace de la foto es demasiado largo.");
        }
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM wa_product_photo WHERE product_id = ?", Integer.class, productId);
        if (count != null && count >= MAX_PER_PRODUCT) {
            throw new BusinessException("Ese producto ya tiene " + MAX_PER_PRODUCT + " fotos.");
        }
        Integer next = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM wa_product_photo WHERE product_id = ?",
                Integer.class, productId);
        jdbc.update("INSERT INTO wa_product_photo (product_id, color_name, image_url, sort_order, created_by) VALUES (?, ?, ?, ?, ?)",
                productId, color == null || color.isBlank() ? null : (color.length() > 80 ? color.substring(0, 80) : color),
                url, next == null ? 1 : next, guard.currentUserId());
        return Map.of("ok", true);
    }

    public void delete(long id) throws BusinessException {
        guard.assertCanEdit();
        if (ready()) {
            jdbc.update("DELETE FROM wa_product_photo WHERE id = ?", id);
        }
    }

    // ------------------------------------------------------------------ bot

    /** Fotos cargadas de esos productos (un nombre puede tener varios códigos), en el orden en que se subieron. */
    List<Map<String, Object>> photosOf(Collection<Long> productIds) {
        if (productIds.isEmpty() || !ready()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>(productIds);
        return jdbc.queryForList("SELECT id, product_id, color_name, image_url, sort_order FROM wa_product_photo "
                + "WHERE product_id = ANY(?) ORDER BY sort_order, id", (Object) ids.toArray(new Long[0]));
    }
}
