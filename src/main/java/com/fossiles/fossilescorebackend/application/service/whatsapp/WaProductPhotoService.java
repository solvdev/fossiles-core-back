package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Fotos por color de cada producto (tabla wa_product_photo). Marketing las va subiendo poco a poco; el bot las usa
 * cuando el cliente pide ver los colores de un producto. Lo que no tenga foto de su color usa la foto de referencia
 * del producto (product.image_url).
 *
 * <p>Un color puede tener varias fotos, una por cada lado (frente, atrás, por dentro…). La primera es la portada: es la
 * única que sale cuando el cliente pide ver los colores; las demás salen cuando pide verlo por otros lados.
 */
@Service
@RequiredArgsConstructor
public class WaProductPhotoService {

    static final int MAX_PER_PRODUCT = 200;
    static final int MAX_PER_COLOR = 10;

    /** Lados que se pueden marcar en una foto. Sin marcar también sirve: sale con los demás lados. */
    static final Set<String> SIDES = Set.of("FRENTE", "ATRAS", "LADO", "DENTRO", "DETALLE", "USO");

    private final JdbcTemplate jdbc;
    private final WaAccessGuard guard;
    private final WaBotRuleService rules;

    private volatile boolean sideColumn;

    /** ¿Ya se corrió 09-fotos-por-lado.sql? Mientras no, las fotos funcionan igual pero no se pueden marcar por lado. */
    boolean sidesReady() {
        if (!sideColumn) {
            sideColumn = Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM information_schema.columns "
                    + "WHERE table_name = 'wa_product_photo' AND column_name = 'side')", Boolean.class));
        }
        return sideColumn;
    }

    private volatile boolean tableReady;

    public boolean ready() {
        if (tableReady) {
            return true;
        }
        try {
            tableReady = Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'wa_product_photo')",
                    Boolean.class));
            return tableReady;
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
        out.put("sidesReady", sidesReady());
        return out;
    }

    /** Productos que ofrece el bot (sin los de otras marcas ni los solo de Entrecueros), con su avance de fotos. */
    public List<Map<String, Object>> summary() throws BusinessException {
        guard.assertCanView();
        if (!ready()) {
            return List.of();
        }
        return jdbc.queryForList("SELECT p.id, p.code, p.name, COALESCE(c.name, '') AS category, "
                + "COALESCE(f.photos, 0) AS photos, COALESCE(f.colors, 0) AS colors, COALESCE(f.cover, p.image_url) AS cover "
                + "FROM product p LEFT JOIN product_category c ON c.id = p.category_id "
                + "LEFT JOIN (SELECT product_id, COUNT(*) AS photos, COUNT(DISTINCT LOWER(color_name)) AS colors, "
                + "(ARRAY_AGG(image_url ORDER BY (color_name IS NULL), sort_order, id))[1] AS cover "
                + "FROM wa_product_photo GROUP BY product_id) f ON f.product_id = p.id "
                + "WHERE f.product_id IS NOT NULL OR (" + rules.compiled().active() + ") ORDER BY p.name, p.code");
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
        String side = side(in.get("side"));
        if (side != null && !sidesReady()) {
            throw new BusinessException("Falta correr el script 09-fotos-por-lado.sql para marcar los lados.");
        }
        Integer ofColor = jdbc.queryForObject("SELECT COUNT(*) FROM wa_product_photo WHERE product_id = ? "
                + "AND LOWER(COALESCE(color_name, '')) = LOWER(COALESCE(?, ''))", Integer.class, productId, color);
        if (ofColor != null && ofColor >= MAX_PER_COLOR) {
            throw new BusinessException("Ese color ya tiene " + MAX_PER_COLOR + " fotos. Quita una para agregar otra.");
        }
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM wa_product_photo WHERE product_id = ?", Integer.class, productId);
        if (count != null && count >= MAX_PER_PRODUCT) {
            throw new BusinessException("Ese producto ya tiene " + MAX_PER_PRODUCT + " fotos.");
        }
        Integer next = jdbc.queryForObject("SELECT COALESCE(MAX(sort_order), 0) + 1 FROM wa_product_photo WHERE product_id = ?",
                Integer.class, productId);
        Long id = jdbc.queryForObject("INSERT INTO wa_product_photo (product_id, color_name, image_url, sort_order, created_by) "
                        + "VALUES (?, ?, ?, ?, ?) RETURNING id", Long.class,
                productId, color == null || color.isBlank() ? null : (color.length() > 80 ? color.substring(0, 80) : color),
                url, next == null ? 1 : next, guard.currentUserId());
        if (side != null) {
            jdbc.update("UPDATE wa_product_photo SET side = ? WHERE id = ?", side, id);
        }
        return Map.of("ok", true);
    }

    /** Marca (o desmarca, con null) qué lado muestra una foto. */
    public void setSide(long id, Map<String, Object> in) throws BusinessException {
        guard.assertCanEdit();
        if (!sidesReady()) {
            throw new BusinessException("Falta correr el script 09-fotos-por-lado.sql para marcar los lados.");
        }
        jdbc.update("UPDATE wa_product_photo SET side = ? WHERE id = ?", side(in.get("side")), id);
    }

    /** Orden de las fotos de un mismo color; la primera es la portada. */
    @Transactional(rollbackFor = Exception.class)
    public void reorder(Map<String, Object> in) throws BusinessException {
        guard.assertCanEdit();
        if (!(in.get("ids") instanceof List<?> raw) || raw.isEmpty()) {
            throw new BusinessException("Faltan las fotos por ordenar.");
        }
        List<Long> ids = raw.stream().filter(Number.class::isInstance).map(n -> ((Number) n).longValue()).distinct().toList();
        Integer groups = jdbc.queryForObject("SELECT COUNT(DISTINCT (product_id, LOWER(COALESCE(color_name, '')))) "
                + "FROM wa_product_photo WHERE id = ANY(?)", Integer.class, (Object) ids.toArray(new Long[0]));
        if (ids.size() != raw.size() || groups == null || groups != 1) {
            throw new BusinessException("Solo se pueden ordenar fotos del mismo producto y color.");
        }
        for (int i = 0; i < ids.size(); i++) {
            jdbc.update("UPDATE wa_product_photo SET sort_order = ? WHERE id = ?", i + 1, ids.get(i));
        }
    }

    private static String side(Object value) throws BusinessException {
        String side = value == null ? "" : value.toString().trim().toUpperCase();
        if (side.isEmpty()) {
            return null;
        }
        if (!SIDES.contains(side)) {
            throw new BusinessException("Ese lado no existe: " + side);
        }
        return side;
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
        return jdbc.queryForList("SELECT id, product_id, color_name, image_url, sort_order, "
                + (sidesReady() ? "side" : "NULL::varchar AS side") + " FROM wa_product_photo "
                + "WHERE product_id = ANY(?) ORDER BY sort_order, id", (Object) ids.toArray(new Long[0]));
    }
}
