package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Herramientas con las que la IA del chatbot consulta el sistema por su cuenta (en vez de recibir todo en el prompt):
 * catálogo, detalle con existencias por color y talla, fotos, formas de pago y envío con tiempos reales de despacho,
 * kioscos, pedidos y garantías del cliente, y pasar a un asesor.
 * Todo es de solo lectura salvo las fotos (se envían después del texto) y el paso a asesor; ambos quedan en {@link Session}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WaBotTools {

    static final int MAX_PHOTOS_PER_ANSWER = 6;
    private static final int MAX_GROUPS = 60;
    private static final String ACTIVE = "COALESCE(UPPER(p.status), 'ACTIVE') NOT IN ('INACTIVE','INACTIVO','INACTIVA',"
            + "'DISCONTINUED','DESCONTINUADO') AND COALESCE(p.sale_price, 0) > 0";
    private static final String NORM = "LOWER(TRANSLATE(%s, 'ÁÉÍÓÚÜÑáéíóúüñ', 'AEIOUUNaeiouun'))";
    /** Kioscos de verdad: fuera el de demostración y Entrecueros (otro canal). */
    /** Días (con decimales) entre la compra y el despacho; sirve igual si las columnas son date o timestamp. */
    private static final String DAYS_TO_DISPATCH = "EXTRACT(EPOCH FROM (CAST(dispatched_at AS timestamp) "
            + "- CAST(CAST(sale_date AS date) AS timestamp))) / 86400.0";
    private static final String REAL_KIOSK = "l.categoria = 'KIOSKO' AND l.code NOT IN ('TST', 'ETRC')";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    /** Estado de una respuesta: a quién se contesta, fotos por enviar, paso a asesor y bitácora para el probador. */
    public static class Session {
        final Long contactId;
        final String phone;
        final List<Photo> photos = new ArrayList<>();
        final List<Map<String, Object>> trace = new ArrayList<>();
        boolean handoff;
        String handoffReason;

        public Session(Long contactId, String phone) {
            this.contactId = contactId;
            this.phone = phone;
        }

        public List<Photo> photos() {
            return photos;
        }

        public List<Map<String, Object>> trace() {
            return trace;
        }

        public boolean handoff() {
            return handoff;
        }
    }

    public record Photo(String code, String url, String caption) {
    }

    // ------------------------------------------------------------------ definiciones

    public List<AiChatClient.ToolDef> definitions() {
        return List.of(
                new AiChatClient.ToolDef("buscar_productos",
                        "Busca en el catálogo de Fossiles (productos activos con precio). Agrupa por nombre: cada línea trae "
                                + "categoría, códigos, rango de precio, si hay en bodega, en cuántos kioscos hay y si tiene foto. "
                                + "Sin texto ni categoría devuelve el resumen por categoría. Úsala para catálogos, precios y "
                                + "«qué tienen de…».",
                        schema(Map.of(
                                "texto", prop("string", "Lo que busca el cliente: estilo, nombre o código (p. ej. «cincho casual», «Adriano», «L-38»)."),
                                "categoria", prop("string", "Categoría, p. ej. CINCHOS, BILLETERAS, BOLSOS, LLAVEROS."),
                                "para", prop("string", "CABALLERO, DAMA, UNISEX o NIÑO."),
                                "precio_min", prop("number", "Precio mínimo en quetzales."),
                                "precio_max", prop("number", "Precio máximo en quetzales.")), List.of())),
                new AiChatClient.ToolDef("ver_producto",
                        "Detalle de un producto por su nombre (como lo dice el cliente) o código: precio, descuento, foto, "
                                + "colores y tallas disponibles en bodega (de ahí salen las ventas en línea) y kioscos que lo tienen. "
                                + "Si el nombre coincide con varios productos, los lista para que preguntes cuál.",
                        schema(Map.of("producto", prop("string", "Nombre como lo escribe el cliente (p. ej. «billetera Giorgio», "
                                + "«el Bob») o código (p. ej. B-56).")), List.of("producto"))),
                new AiChatClient.ToolDef("enviar_fotos",
                        "Envía al cliente por WhatsApp la foto de cada producto, con nombre y precio. Acepta el nombre tal como "
                                + "lo dice el cliente (no hace falta el código). Se mandan justo después de tu respuesta, así que en "
                                + "tu texto di que ahí van las fotos. Si un nombre coincide con varios productos, te dice cuáles para "
                                + "que preguntes. Máximo " + MAX_PHOTOS_PER_ANSWER + " fotos por respuesta.",
                        schema(Map.of("productos", Map.of("type", "array", "items", Map.of("type", "string"),
                                "description", "Nombres o códigos, p. ej. [\"billetera Giorgio\", \"cincho Bob\"].")),
                                List.of("productos"))),
                new AiChatClient.ToolDef("formas_pago_y_envio",
                        "Formas de pago, paqueterías y costo de envío que se usan en las ventas en línea, y cuántos días tarda "
                                + "en despacharse un pedido (si hay en bodega y si se fabrica), según los pedidos reales recientes.",
                        schema(Map.of(), List.of())),
                new AiChatClient.ToolDef("buscar_kioscos",
                        "Kioscos de Fossiles con su dirección. Filtra por lugar (departamento, municipio, centro comercial o "
                                + "zona) y, si das un producto, solo los que lo tienen con sus unidades por color y talla "
                                + "(úsala para «¿cuántos hay en tal kiosco?»).",
                        schema(Map.of(
                                "lugar", prop("string", "Departamento, municipio, centro comercial o zona."),
                                "producto", prop("string", "Nombre o código del producto para ver en qué kioscos hay.")), List.of())),
                new AiChatClient.ToolDef("pedidos_del_cliente",
                        "Pedidos en línea de este cliente (estado, paquetería, guía, fecha de despacho), sus compras en kioscos "
                                + "y sus garantías vigentes. Úsala si pregunta por su pedido, su compra o su garantía.",
                        schema(Map.of(), List.of())),
                new AiChatClient.ToolDef("pasar_a_asesor",
                        "Pasa la conversación a un asesor humano y pausa el bot para este cliente. Úsala si pide una persona, "
                                + "tiene un reclamo, quiere cerrar una compra con datos de pago, o no puedes resolver con el sistema.",
                        schema(Map.of("motivo", prop("string", "Motivo breve para el asesor.")), List.of("motivo"))));
    }

    // ------------------------------------------------------------------ ejecución

    public String run(Session session, String name, JsonNode args) {
        String result;
        try {
            result = switch (name) {
                case "buscar_productos" -> searchProducts(text(args, "texto"), text(args, "categoria"), text(args, "para"),
                        number(args, "precio_min"), number(args, "precio_max"));
                case "ver_producto" -> productDetail(firstText(args, "producto", "codigo", "nombre"));
                case "enviar_fotos" -> queuePhotos(session, firstNode(args, "productos", "codigos", "producto", "codigo", "nombre"));
                case "formas_pago_y_envio" -> paymentAndShipping();
                case "buscar_kioscos" -> kiosks(text(args, "lugar"), firstText(args, "producto", "codigo"));
                case "pedidos_del_cliente" -> customerOrders(session);
                case "pasar_a_asesor" -> {
                    session.handoff = true;
                    session.handoffReason = text(args, "motivo");
                    yield "Listo: un asesor continuará esta conversación y el bot queda en pausa para este cliente. "
                            + "Despídete en una frase diciendo que un asesor le escribe por aquí.";
                }
                default -> "Herramienta desconocida: " + name;
            };
        } catch (Exception ex) {
            log.warn("Chatbot: la herramienta {} falló: {}", name, ex.getMessage());
            result = "No se pudo consultar el sistema (" + name + "). Dile al cliente que un asesor lo confirma.";
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("tool", name);
        entry.put("args", objectMapper.convertValue(args, Object.class));
        entry.put("result", result.length() > 1500 ? result.substring(0, 1500) + "…" : result);
        session.trace.add(entry);
        return result;
    }

    // ------------------------------------------------------------------ catálogo

    String searchProducts(String text, String category, String audience, BigDecimal minPrice, BigDecimal maxPrice) {
        Set<String> words = nameWords(text);
        String exactCode = text == null ? null : text.trim().toUpperCase(Locale.ROOT);
        if (words.isEmpty() && exactCode != null && exactCode.length() < 4) {
            exactCode = exactCode.isEmpty() ? null : exactCode;
        }
        if (words.isEmpty() && exactCode == null && category == null && audience == null && minPrice == null && maxPrice == null) {
            return categorySummary();
        }
        List<Object> args = new ArrayList<>();
        StringBuilder score = new StringBuilder("0");
        for (String w : words) {
            score.append(" + CASE WHEN ").append(String.format(NORM, "p.name")).append(" LIKE ? OR ")
                    .append(String.format(NORM, "COALESCE(c.name, '')")).append(" LIKE ? OR LOWER(p.code) LIKE ? THEN 1 ELSE 0 END");
            args.add("%" + w + "%");
            args.add("%" + w + "%");
            args.add("%" + w + "%");
        }
        if (exactCode != null) {
            score.append(" + CASE WHEN UPPER(p.code) = ? THEN 5 ELSE 0 END");
            args.add(exactCode);
        }
        StringBuilder where = new StringBuilder(ACTIVE);
        if (category != null) {
            where.append(" AND ").append(String.format(NORM, "COALESCE(c.name, '')")).append(" LIKE ?");
            args.add("%" + WaChatbotService.plain(singular(category)) + "%");
        }
        appendAudience(where, args, audience);
        if (minPrice != null) {
            where.append(" AND COALESCE(NULLIF(p.discounted_price, 0), p.sale_price) >= ?");
            args.add(minPrice);
        }
        if (maxPrice != null) {
            where.append(" AND COALESCE(NULLIF(p.discounted_price, 0), p.sale_price) <= ?");
            args.add(maxPrice);
        }
        boolean hasText = !words.isEmpty() || exactCode != null;
        List<Map<String, Object>> rows = jdbc.queryForList("WITH m AS (SELECT p.id, p.code, p.name, p.sale_price, p.discounted_price, "
                + "p.image_url, p.audience_category, COALESCE(c.name, 'sin categoría') AS category, (" + score + ") AS score "
                + "FROM product p LEFT JOIN product_category c ON c.id = p.category_id WHERE " + where + ") "
                + "SELECT m.category, m.name, COUNT(*) AS n, STRING_AGG(m.code, ', ' ORDER BY m.code) AS codes, "
                + "MIN(m.sale_price) AS min_price, MAX(m.sale_price) AS max_price, "
                + "MIN(CASE WHEN m.discounted_price > 0 AND m.discounted_price < m.sale_price THEN m.discounted_price END) AS min_discount, "
                + "COUNT(*) FILTER (WHERE m.image_url LIKE 'http%') AS photos, MAX(m.audience_category) AS audience, "
                + "COALESCE(SUM((SELECT SUM(x.quantity) FROM product_inventory_location x JOIN locations l ON l.id = x.location_id "
                + "WHERE x.product_id = m.id AND l.code = 'BODEGA_PT')), 0) AS warehouse, "
                + "(SELECT COUNT(DISTINCT ks.location_id) FROM kiosco_stock ks JOIN locations l ON l.id = ks.location_id "
                + "WHERE ks.product_id = ANY(ARRAY_AGG(m.id)) AND ks.current_stock > 0 AND " + REAL_KIOSK + ") AS kiosks, "
                + "MAX(m.score) AS score, COUNT(*) OVER () AS total_groups FROM m "
                + (hasText ? "WHERE m.score > 0 " : "")
                + "GROUP BY m.category, m.name ORDER BY MAX(m.score) DESC, m.category, m.name LIMIT " + MAX_GROUPS, args.toArray());
        if (rows.isEmpty()) {
            return "No hay productos activos que coincidan. Resumen del catálogo para ofrecer alternativas:\n" + categorySummary();
        }
        StringBuilder sb = new StringBuilder("Productos (nombre; categoría; para; códigos; precio; existencias; foto):");
        for (Map<String, Object> r : rows) {
            long n = ((Number) r.get("n")).longValue();
            BigDecimal min = (BigDecimal) r.get("min_price");
            BigDecimal max = (BigDecimal) r.get("max_price");
            sb.append("\n- ").append(r.get("name")).append("; ").append(r.get("category"));
            if (r.get("audience") != null) {
                sb.append("; ").append(r.get("audience"));
            }
            sb.append("; ").append(n == 1 ? "código " : n + " códigos: ").append(WaChatbotService.shortCodes(String.valueOf(r.get("codes"))))
                    .append("; ").append(money(min));
            if (max != null && max.compareTo(min) != 0) {
                sb.append(" a ").append(money(max));
            }
            if (r.get("min_discount") instanceof BigDecimal d) {
                sb.append(" (con descuento desde ").append(money(d)).append(")");
            }
            long warehouse = ((Number) r.get("warehouse")).longValue();
            long kiosks = ((Number) r.get("kiosks")).longValue();
            sb.append("; ").append(warehouse > 0 ? "disponible en bodega" : "sin existencia en bodega (se fabrica)");
            if (kiosks > 0) {
                sb.append(", en ").append(kiosks).append(kiosks == 1 ? " kiosco" : " kioscos");
            }
            long photos = ((Number) r.get("photos")).longValue();
            sb.append("; ").append(photos == 0 ? "sin foto" : photos == n ? "con foto" : photos + " con foto");
        }
        long total = ((Number) rows.get(0).get("total_groups")).longValue();
        if (total > rows.size()) {
            sb.append("\n(Hay ").append(total - rows.size()).append(" productos más; filtra por categoría, para quién o precio.)");
        }
        return sb.toString();
    }

    private String categorySummary() {
        List<Map<String, Object>> cats = jdbc.queryForList("SELECT COALESCE(c.name, 'Otros') AS category, COUNT(DISTINCT p.name) AS n, "
                + "MIN(p.sale_price) AS min_price, MAX(p.sale_price) AS max_price FROM product p "
                + "LEFT JOIN product_category c ON c.id = p.category_id WHERE " + ACTIVE
                + " GROUP BY COALESCE(c.name, 'Otros') ORDER BY COUNT(*) DESC");
        StringBuilder sb = new StringBuilder("Catálogo por categoría (estilos y rango de precio):");
        for (Map<String, Object> c : cats) {
            sb.append("\n- ").append(c.get("category")).append(": ").append(c.get("n")).append(" estilos, de ")
                    .append(money((BigDecimal) c.get("min_price"))).append(" a ").append(money((BigDecimal) c.get("max_price")));
        }
        return sb.toString();
    }

    String productDetail(String codeOrName) {
        if (codeOrName == null) {
            return "Indica el código o el nombre del producto.";
        }
        List<Map<String, Object>> products = findProducts(codeOrName);
        if (products.isEmpty()) {
            return "No encontré un producto activo con «" + codeOrName + "». Usa buscar_productos.";
        }
        String ambiguous = ambiguity(codeOrName, products);
        if (ambiguous != null) {
            return ambiguous;
        }
        if (products.size() > 1) {
            StringBuilder sb = new StringBuilder("«").append(products.get(0).get("name")).append("» tiene ").append(products.size())
                    .append(" códigos; pide ver_producto con el código que interese:");
            for (Map<String, Object> p : products.subList(0, Math.min(25, products.size()))) {
                sb.append("\n- ").append(p.get("code")).append(": ").append(money((BigDecimal) p.get("sale_price")))
                        .append(", ").append(warehouseUnits(((Number) p.get("id")).longValue()) > 0
                                ? "disponible en bodega" : "se fabrica")
                        .append(isUrl(p.get("image_url")) ? ", con foto" : ", sin foto");
            }
            return sb.toString();
        }
        Map<String, Object> p = products.get(0);
        long id = ((Number) p.get("id")).longValue();
        StringBuilder sb = new StringBuilder();
        sb.append(p.get("name")).append(" (código ").append(p.get("code")).append(", ").append(p.get("category"));
        if (p.get("audience_category") != null) {
            sb.append(", ").append(p.get("audience_category"));
        }
        if (p.get("cincho_type") != null) {
            sb.append(", cincho ").append(String.valueOf(p.get("cincho_type")).toLowerCase(Locale.ROOT));
        }
        if (Boolean.TRUE.equals(p.get("cincho_for_kids"))) {
            sb.append(", de niño");
        }
        sb.append(")\nPrecio: ").append(money((BigDecimal) p.get("sale_price")));
        if (p.get("discounted_price") instanceof BigDecimal d && d.signum() > 0 && d.compareTo((BigDecimal) p.get("sale_price")) < 0) {
            sb.append(" (con descuento: ").append(money(d)).append(")");
        }
        sb.append("\nFoto: ").append(isUrl(p.get("image_url")) ? "sí (puedes enviarla con enviar_fotos)" : "no hay");

        List<Map<String, Object>> warehouse = jdbc.queryForList("SELECT COALESCE(co.name, 'sin color') AS color, SUM(x.quantity) AS qty, "
                + "STRING_AGG(x.sizes_data, '|') AS sizes FROM product_inventory_location x JOIN locations l ON l.id = x.location_id "
                + "LEFT JOIN colors co ON co.id = x.color_id WHERE x.product_id = ? AND l.code = 'BODEGA_PT' AND x.quantity > 0 "
                + "GROUP BY COALESCE(co.name, 'sin color') ORDER BY 1", id);
        if (warehouse.isEmpty()) {
            sb.append("\nBodega (ventas en línea): sin existencia; se fabrica bajo pedido (ver tiempos en formas_pago_y_envio).");
        } else {
            // Cantidades de bodega no se comparten con el cliente: solo qué colores y tallas hay.
            sb.append("\nBodega (ventas en línea), disponible en:");
            for (Map<String, Object> w : warehouse) {
                sb.append("\n- ").append(w.get("color"));
                String sizes = sizes((String) w.get("sizes"), false);
                if (!sizes.isEmpty()) {
                    sb.append(" (tallas ").append(sizes).append(")");
                }
            }
        }
        List<Map<String, Object>> kiosks = jdbc.queryForList("SELECT l.name AS kiosk, COALESCE(co.name, 'sin color') AS color, "
                + "SUM(ks.current_stock) AS qty FROM kiosco_stock ks JOIN locations l ON l.id = ks.location_id "
                + "LEFT JOIN colors co ON co.id = ks.color_id WHERE ks.product_id = ? AND ks.current_stock > 0 AND " + REAL_KIOSK
                + " GROUP BY l.name, COALESCE(co.name, 'sin color') ORDER BY l.name, 2", id);
        if (!kiosks.isEmpty()) {
            Map<String, List<String>> byKiosk = new TreeMap<>();
            for (Map<String, Object> k : kiosks) {
                byKiosk.computeIfAbsent(kioskName(k.get("kiosk")), x -> new ArrayList<>())
                        .add(k.get("color") + " " + Math.round(((Number) k.get("qty")).doubleValue()) + " u.");
            }
            sb.append("\nKioscos que lo tienen (").append(byKiosk.size()).append("):");
            int shown = 0;
            for (Map.Entry<String, List<String>> e : byKiosk.entrySet()) {
                if (shown++ >= 15) {
                    sb.append("\n- y ").append(byKiosk.size() - 15).append(" kioscos más (usa buscar_kioscos con el lugar)");
                    break;
                }
                sb.append("\n- ").append(e.getKey()).append(": ").append(String.join(", ", e.getValue()));
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ fotos

    String queuePhotos(Session session, JsonNode requested) {
        List<String> wanted = new ArrayList<>();
        if (requested != null && requested.isArray()) {
            requested.forEach(c -> wanted.add(c.asText("").trim()));
        } else if (requested != null && requested.isTextual()) {
            wanted.add(requested.asText().trim());
        }
        List<String> queued = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        List<String> ambiguous = new ArrayList<>();
        for (String item : wanted) {
            if (item.isEmpty()) {
                continue;
            }
            List<Map<String, Object>> products = findProducts(item);
            if (products.isEmpty()) {
                missing.add(item + " (no existe en el catálogo)");
                continue;
            }
            String many = ambiguity(item, products);
            if (many != null) {
                ambiguous.add(many);
                continue;
            }
            // Un mismo nombre puede tener varios códigos (colores/variantes): hasta 3 fotos distintas.
            Set<String> urls = new LinkedHashSet<>();
            int before = session.photos.size();
            for (Map<String, Object> p : products) {
                if (!isUrl(p.get("image_url")) || urls.size() >= 3) {
                    continue;
                }
                String url = String.valueOf(p.get("image_url"));
                String code = String.valueOf(p.get("code"));
                if (!urls.add(url) || session.photos.stream().anyMatch(ph -> ph.url().equals(url))) {
                    continue;
                }
                if (session.photos.size() >= MAX_PHOTOS_PER_ANSWER) {
                    missing.add(p.get("name") + " (límite de " + MAX_PHOTOS_PER_ANSWER + " fotos por mensaje)");
                    break;
                }
                session.photos.add(new Photo(code, url, p.get("name") + " (" + code + ") · " + money((BigDecimal) p.get("sale_price"))));
                queued.add(p.get("name") + " (" + code + ")");
            }
            if (session.photos.size() == before && urls.isEmpty()) {
                missing.add(products.get(0).get("name") + " (no tiene foto cargada)");
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!queued.isEmpty()) {
            sb.append("Se enviarán después de tu mensaje las fotos de: ").append(String.join(", ", queued)).append(".");
        }
        if (!missing.isEmpty()) {
            sb.append(sb.length() > 0 ? " " : "").append("Sin foto: ").append(String.join(", ", missing))
                    .append(". No prometas esas fotos; ofrece que un asesor las consiga.");
        }
        for (String a : ambiguous) {
            sb.append(sb.length() > 0 ? "\n" : "").append(a);
        }
        return sb.length() == 0 ? "No se indicó ningún producto." : sb.toString();
    }

    // ------------------------------------------------------------------ pago, envío y tiempos

    String paymentAndShipping() {
        Timestamp sixMonths = Timestamp.valueOf(LocalDateTime.now().minusMonths(6));
        Timestamp threeMonths = Timestamp.valueOf(LocalDateTime.now().minusMonths(3));
        StringBuilder sb = new StringBuilder("Formas de pago en ventas en línea (últimos 6 meses):");
        List<Map<String, Object>> pays = jdbc.queryForList("SELECT REGEXP_REPLACE(UPPER(payment_method), '_(PAGADO|PENDIENTE|LISTO)$', '') "
                + "AS method, COUNT(*) AS n FROM online_sale WHERE payment_method IS NOT NULL AND sale_date >= ? "
                + "AND COALESCE(status, '') NOT IN ('ANULADA') GROUP BY 1 ORDER BY 2 DESC", sixMonths);
        long payTotal = pays.stream().mapToLong(r -> ((Number) r.get("n")).longValue()).sum();
        for (Map<String, Object> r : pays) {
            sb.append("\n- ").append(paymentLabel(String.valueOf(r.get("method")))).append(" (")
                    .append(pct(((Number) r.get("n")).longValue(), payTotal)).append(" de los pedidos)");
        }

        sb.append("\n\nPaqueterías y costo de envío cobrado (últimos 3 meses):");
        List<Map<String, Object>> carriers = jdbc.queryForList("SELECT shipping_carrier AS carrier, shipping_cost AS cost, COUNT(*) AS n "
                + "FROM online_sale WHERE shipping_carrier IS NOT NULL AND sale_date >= ? AND COALESCE(status, '') NOT IN ('ANULADA') "
                + "GROUP BY 1, 2 ORDER BY 1, 3 DESC", threeMonths);
        Map<String, List<String>> byCarrier = new LinkedHashMap<>();
        Map<String, Long> carrierTotals = new LinkedHashMap<>();
        for (Map<String, Object> r : carriers) {
            carrierTotals.merge(String.valueOf(r.get("carrier")), ((Number) r.get("n")).longValue(), Long::sum);
        }
        for (Map<String, Object> r : carriers) {
            String c = String.valueOf(r.get("carrier"));
            long n = ((Number) r.get("n")).longValue();
            if (n * 20 < carrierTotals.get(c)) {
                continue; // menos del 5 %: casos sueltos
            }
            byCarrier.computeIfAbsent(c, x -> new ArrayList<>())
                    .add(money((BigDecimal) r.get("cost")) + " en " + pct(n, carrierTotals.get(c)));
        }
        for (Map.Entry<String, List<String>> e : byCarrier.entrySet()) {
            sb.append("\n- ").append(carrierLabel(e.getKey())).append(": ").append(String.join(", ", e.getValue()));
        }
        sb.append("\nSi hay más de un costo y la INFORMACIÓN DE LA TIENDA no dice cuándo aplica cada uno, menciona el más "
                + "común y que el asesor lo confirma al cerrar.");

        sb.append("\n\nDías desde la compra hasta que se despacha (pedidos de los últimos 4 meses):");
        List<Map<String, Object>> times = jdbc.queryForList("SELECT COALESCE(in_production_order, false) AS produced, COUNT(*) AS n, "
                + "PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY " + DAYS_TO_DISPATCH + ") AS median, "
                + "PERCENTILE_CONT(0.8) WITHIN GROUP (ORDER BY " + DAYS_TO_DISPATCH + ") AS p80 "
                + "FROM online_sale WHERE dispatched_at IS NOT NULL AND sale_date >= ? AND CAST(dispatched_at AS timestamp) >= CAST(CAST(sale_date AS date) AS timestamp) "
                + "GROUP BY 1 ORDER BY 1", Timestamp.valueOf(LocalDateTime.now().minusMonths(4)));
        for (Map<String, Object> r : times) {
            boolean produced = Boolean.TRUE.equals(r.get("produced"));
            sb.append("\n- ").append(produced ? "Si se fabrica (no hay en bodega)" : "Si hay en bodega").append(": la mitad sale en ")
                    .append(days(r.get("median"))).append(" o menos y 8 de cada 10 en ").append(days(r.get("p80")))
                    .append(" o menos (").append(((Number) r.get("n")).longValue()).append(" pedidos).");
        }
        sb.append("\nA eso súmale el tránsito de la paquetería; si la INFORMACIÓN DE LA TIENDA no lo dice, no lo inventes. "
                + "Datos bancarios para depósito: solo los de la INFORMACIÓN DE LA TIENDA.");
        return sb.toString();
    }

    // ------------------------------------------------------------------ kioscos

    String kiosks(String place, String code) {
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(REAL_KIOSK);
        Set<String> words = WaChatbotService.keywords(place);
        if (place != null && words.isEmpty()) {
            words = new LinkedHashSet<>(List.of(WaChatbotService.plain(place.trim())));
        }
        if (!words.isEmpty()) {
            String haystack = String.format(NORM, "CONCAT_WS(' ', l.name, l.departamento, l.municipio, l.fel_municipio, "
                    + "l.fel_departamento, l.fel_address_line, 'zona ' || l.zona)");
            List<String> ors = new ArrayList<>();
            for (String w : words) {
                ors.add(haystack + " LIKE ?");
                args.add("%" + w + "%");
            }
            where.append(" AND (").append(String.join(" OR ", ors)).append(")");
        }
        Long[] productIds = null;
        String productName = null;
        if (code != null) {
            List<Map<String, Object>> products = findProducts(code);
            if (products.isEmpty()) {
                return "No encontré el producto «" + code + "».";
            }
            String many = ambiguity(code, products);
            if (many != null) {
                return many;
            }
            productName = String.valueOf(products.get(0).get("name"));
            productIds = products.stream().map(p -> ((Number) p.get("id")).longValue()).toArray(Long[]::new);
            where.append(" AND EXISTS (SELECT 1 FROM kiosco_stock ks WHERE ks.location_id = l.id AND ks.current_stock > 0 "
                    + "AND ks.product_id = ANY(?))");
            args.add(productIds);
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT l.id, l.name, l.departamento, l.municipio, l.fel_address_line "
                + "FROM locations l WHERE " + where + " ORDER BY l.departamento, l.name", args.toArray());
        if (rows.isEmpty()) {
            return code != null ? "Ningún kiosco tiene ese producto" + (place != null ? " en " + place : "") + "."
                    : "No hay kioscos que coincidan con «" + place + "».";
        }
        // Con producto: unidades en cada kiosco por color y talla (las de kiosco sí se le dicen al cliente).
        Map<Long, List<String>> stockByKiosk = new LinkedHashMap<>();
        if (productIds != null) {
            for (Map<String, Object> k : jdbc.queryForList("SELECT ks.location_id, COALESCE(co.name, 'sin color') AS color, "
                    + "SUM(ks.current_stock) AS qty, STRING_AGG(ks.sizes_data, '|') AS sizes FROM kiosco_stock ks "
                    + "LEFT JOIN colors co ON co.id = ks.color_id WHERE ks.product_id = ANY(?) AND ks.current_stock > 0 "
                    + "GROUP BY ks.location_id, COALESCE(co.name, 'sin color') ORDER BY 2", (Object) productIds)) {
                String sizes = sizes((String) k.get("sizes"), true);
                stockByKiosk.computeIfAbsent(((Number) k.get("location_id")).longValue(), x -> new ArrayList<>())
                        .add(k.get("color") + " " + Math.round(((Number) k.get("qty")).doubleValue()) + " u."
                                + (sizes.isEmpty() ? "" : " (tallas " + sizes + ")"));
            }
        }
        StringBuilder sb = new StringBuilder(productName != null ? productName + " en " : "")
                .append(rows.size()).append(rows.size() == 1 ? " kiosco:" : " kioscos:");
        boolean withAddress = rows.size() <= 12;
        for (Map<String, Object> r : rows) {
            sb.append("\n- ").append(kioskName(r.get("name"))).append(" (").append(r.get("municipio")).append(", ")
                    .append(r.get("departamento")).append(")");
            List<String> stock = stockByKiosk.get(((Number) r.get("id")).longValue());
            if (stock != null) {
                sb.append(" — ").append(String.join("; ", stock));
            }
            if (withAddress && r.get("fel_address_line") != null) {
                sb.append(": ").append(String.valueOf(r.get("fel_address_line")).replaceAll("\\s+", " ").trim());
            }
        }
        if (!withAddress) {
            sb.append("\n(Para la dirección exacta, busca con el lugar.)");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ cliente

    String customerOrders(Session session) {
        if (session.phone == null || session.phone.length() < 8) {
            return "No hay número del cliente para buscar sus pedidos (en el probador, escribe un teléfono).";
        }
        String last8 = "%" + session.phone.substring(session.phone.length() - 8);
        StringBuilder sb = new StringBuilder();
        List<Map<String, Object>> online = jdbc.queryForList("SELECT sale_number, sale_date, product_name, color_name, size, quantity, "
                + "status, shipping_carrier, guide_number, dispatched_at, total_amount FROM online_sale "
                + "WHERE REGEXP_REPLACE(COALESCE(phone, ''), '\\D', '', 'g') LIKE ? OR REGEXP_REPLACE(COALESCE(phone2, ''), '\\D', '', 'g') LIKE ? "
                + "ORDER BY sale_date DESC, id DESC LIMIT 8", last8, last8);
        if (online.isEmpty()) {
            sb.append("Pedidos en línea: ninguno con este número.");
        } else {
            sb.append("Pedidos en línea:");
            for (Map<String, Object> r : online) {
                sb.append("\n- ").append(r.get("sale_number") != null ? r.get("sale_number") : "sin número").append(" del ")
                        .append(String.valueOf(r.get("sale_date")).substring(0, 10)).append(": ").append(r.get("product_name"));
                if (r.get("color_name") != null) {
                    sb.append(" ").append(r.get("color_name"));
                }
                if (r.get("size") != null && !String.valueOf(r.get("size")).isBlank()) {
                    sb.append(" talla ").append(r.get("size"));
                }
                sb.append(" — ").append(orderStatus(String.valueOf(r.get("status"))));
                if (r.get("dispatched_at") != null) {
                    sb.append(", despachado el ").append(String.valueOf(r.get("dispatched_at")).substring(0, 10));
                }
                if (r.get("shipping_carrier") != null) {
                    sb.append(" por ").append(carrierLabel(String.valueOf(r.get("shipping_carrier"))));
                }
                if (r.get("guide_number") != null && !String.valueOf(r.get("guide_number")).isBlank()) {
                    sb.append(", guía ").append(r.get("guide_number"));
                }
            }
        }
        List<Map<String, Object>> kiosk = jdbc.queryForList("SELECT s.sale_date, i.product_name, i.color_name, l.name AS kiosk "
                + "FROM kiosk_sale s JOIN kiosk_sale_item i ON i.kiosk_sale_id = s.id LEFT JOIN locations l ON l.id = s.kiosk_location_id "
                + "WHERE s.phone IS NOT NULL AND REGEXP_REPLACE(s.phone, '\\D', '', 'g') LIKE ? AND COALESCE(s.status, '') <> 'VOID' "
                + "ORDER BY s.sale_date DESC LIMIT 6", last8);
        if (!kiosk.isEmpty()) {
            sb.append("\nCompras en kioscos:");
            for (Map<String, Object> r : kiosk) {
                sb.append("\n- ").append(String.valueOf(r.get("sale_date")).substring(0, 10)).append(": ").append(r.get("product_name"));
                if (r.get("color_name") != null) {
                    sb.append(" ").append(r.get("color_name"));
                }
                if (r.get("kiosk") != null) {
                    sb.append(" en ").append(kioskName(r.get("kiosk")));
                }
            }
        }
        if (session.contactId != null) {
            List<Map<String, Object>> warranties = jdbc.queryForList("SELECT invoice_label, ends_on FROM wa_warranty "
                    + "WHERE contact_id = ? AND status = 'ACTIVA' ORDER BY ends_on DESC LIMIT 5", session.contactId);
            if (!warranties.isEmpty()) {
                sb.append("\nGarantías vigentes:");
                for (Map<String, Object> w : warranties) {
                    sb.append("\n- Factura ").append(w.get("invoice_label")).append(", vale hasta ").append(w.get("ends_on"));
                }
                sb.append("\nPara usarla, el cliente lleva el producto y su factura a cualquier kiosco.");
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ utilidades

    /**
     * Productos por código, nombre exacto o, si no, por las palabras del nombre como las escribe el cliente
     * («billetera giorgio», «el bob negro»): se quedan los que más palabras comparten con el nombre.
     */
    private List<Map<String, Object>> findProducts(String codeOrName) {
        String q = codeOrName.trim();
        String select = "SELECT p.id, p.code, p.name, p.sale_price, p.discounted_price, p.image_url, p.audience_category, "
                + "p.cincho_type, p.cincho_for_kids, COALESCE(c.name, 'sin categoría') AS category FROM product p "
                + "LEFT JOIN product_category c ON c.id = p.category_id WHERE " + ACTIVE;
        List<Map<String, Object>> byCode = jdbc.queryForList(select + " AND UPPER(p.code) = UPPER(?)", q);
        if (!byCode.isEmpty()) {
            return byCode;
        }
        List<Map<String, Object>> byName = jdbc.queryForList(select + " AND " + String.format(NORM, "p.name") + " = ? ORDER BY p.code",
                WaChatbotService.plain(q));
        if (!byName.isEmpty()) {
            return byName;
        }
        Set<String> words = nameWords(q);
        if (words.isEmpty()) {
            return List.of();
        }
        StringBuilder score = new StringBuilder("0");
        List<Object> args = new ArrayList<>();
        for (String w : words) {
            score.append(" + CASE WHEN ").append(String.format(NORM, "p.name")).append(" LIKE ? THEN 2 ")
                    .append("WHEN ").append(String.format(NORM, "COALESCE(c.name, '')")).append(" LIKE ? THEN 1 ELSE 0 END");
            args.add("%" + w + "%");
            args.add("%" + w + "%");
        }
        List<Map<String, Object>> scored = jdbc.queryForList("SELECT * FROM (SELECT x.*, MAX(x.score) OVER () AS best FROM ("
                + select.replace("SELECT p.id,", "SELECT (" + score + ") AS score, p.id,") + ") x) y "
                + "WHERE y.score > 1 AND y.score = y.best ORDER BY y.name, y.code LIMIT 60", args.toArray());
        return scored;
    }

    /** Si las coincidencias son de varios productos distintos (p. ej. billetera y cincho Giorgio), pide aclarar. */
    private String ambiguity(String asked, List<Map<String, Object>> products) {
        Map<String, List<Map<String, Object>>> byName = new LinkedHashMap<>();
        for (Map<String, Object> p : products) {
            byName.computeIfAbsent(String.valueOf(p.get("name")), k -> new ArrayList<>()).add(p);
        }
        if (byName.size() <= 1) {
            return null;
        }
        StringBuilder sb = new StringBuilder("«").append(asked).append("» coincide con ").append(byName.size())
                .append(" productos; pregunta al cliente cuál quiere:");
        int shown = 0;
        for (Map.Entry<String, List<Map<String, Object>>> e : byName.entrySet()) {
            if (shown++ >= 12) {
                sb.append("\n- y ").append(byName.size() - 12).append(" más");
                break;
            }
            Map<String, Object> first = e.getValue().get(0);
            sb.append("\n- ").append(e.getKey()).append(" (").append(first.get("category")).append(", ")
                    .append(money((BigDecimal) first.get("sale_price"))).append(")");
        }
        return sb.toString();
    }

    private static final Set<String> NAME_STOP = Set.of("foto", "fotos", "imagen", "imagenes", "muestrame", "muestra",
            "mandame", "manda", "enviame", "envia", "pasame", "quiero", "quisiera", "tienen", "tiene", "tienes", "hay", "del",
            "las", "los", "una", "uno", "unos", "unas", "que", "con", "por", "sin", "mas", "muy", "ese", "esa", "eso", "este",
            "esta", "esos", "esas", "estos", "estas", "precio", "cuanto", "cuesta", "vale", "modelo", "producto", "productos",
            "ver", "verlo", "verla", "porfa", "favor", "hola", "gracias", "para", "como", "donde", "algun", "alguna",
            "disponible", "color", "talla", "tallas", "colores", "bonito", "bonita", "otro", "otra");

    /** Palabras para buscar por nombre: desde 3 letras (hay nombres como «Bob»), sin muletillas, en singular. */
    static Set<String> nameWords(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null) {
            return out;
        }
        for (String raw : WaChatbotService.plain(text).split("[^a-z0-9]+")) {
            if (raw.length() < 3 || NAME_STOP.contains(raw)) {
                continue;
            }
            out.add(raw.length() > 4 && raw.endsWith("s") ? raw.substring(0, raw.length() - 1) : raw);
            if (out.size() >= 6) {
                break;
            }
        }
        return out;
    }

    private long warehouseUnits(long productId) {
        Long n = jdbc.queryForObject("SELECT COALESCE(SUM(x.quantity), 0) FROM product_inventory_location x JOIN locations l "
                + "ON l.id = x.location_id WHERE x.product_id = ? AND l.code = 'BODEGA_PT'", Long.class, productId);
        return n == null ? 0 : n;
    }

    private void appendAudience(StringBuilder where, List<Object> args, String audience) {
        if (audience == null) {
            return;
        }
        String a = WaChatbotService.plain(audience);
        if (a.startsWith("nin") || a.contains("kid") || a.contains("infantil")) {
            where.append(" AND COALESCE(p.cincho_for_kids, false)");
        } else if (a.startsWith("caballero") || a.startsWith("hombre")) {
            where.append(" AND UPPER(COALESCE(p.audience_category, '')) IN ('CABALLERO', 'UNISEX')");
        } else if (a.startsWith("dama") || a.startsWith("mujer")) {
            where.append(" AND UPPER(COALESCE(p.audience_category, '')) IN ('DAMA', 'UNISEX')");
        } else if (a.startsWith("unisex")) {
            where.append(" AND UPPER(COALESCE(p.audience_category, '')) = 'UNISEX'");
        }
    }

    /**
     * sizes_data trae {"talla": cantidad} por registro; junta y deja las tallas con existencia.
     * withCounts=false da solo las tallas (bodega: las cantidades no se comparten con el cliente).
     */
    private String sizes(String joined, boolean withCounts) {
        if (joined == null || joined.isBlank()) {
            return "";
        }
        Map<String, Double> total = new TreeMap<>((a, b) -> {
            try {
                return Double.compare(Double.parseDouble(a), Double.parseDouble(b));
            } catch (NumberFormatException ex) {
                return a.compareTo(b);
            }
        });
        for (String part : joined.split("\\|")) {
            try {
                JsonNode node = objectMapper.readTree(part);
                node.fields().forEachRemaining(e -> total.merge(e.getKey(), e.getValue().asDouble(0), Double::sum));
            } catch (Exception ignored) {
                // registro sin tallas o con formato viejo
            }
        }
        List<String> out = new ArrayList<>();
        total.forEach((size, qty) -> {
            if (qty > 0) {
                out.add(withCounts ? size + " (" + Math.round(qty) + ")" : size);
            }
        });
        return String.join(", ", out);
    }

    private static String paymentLabel(String method) {
        return switch (method) {
            case "CONTRA_ENTREGA" -> "Pago contra entrega (se paga al recibir)";
            case "DEPOSITO" -> "Depósito o transferencia bancaria";
            case "VISALINK" -> "Link de pago con tarjeta (VisaLink)";
            case "TARJETA" -> "Tarjeta de crédito o débito";
            default -> method.replace('_', ' ').toLowerCase(Locale.ROOT);
        };
    }

    private static String carrierLabel(String carrier) {
        return switch (carrier) {
            case "FORZA_DELIVERY" -> "Forza Delivery";
            case "GUATEX" -> "Guatex";
            case "MOTORISTA" -> "Motorista de Fossiles";
            default -> carrier.replace('_', ' ');
        };
    }

    private static String orderStatus(String status) {
        return switch (status) {
            case "PENDIENTE" -> "pendiente de preparar";
            case "EN_PRODUCCION" -> "en fabricación";
            case "PRODUCIDO" -> "fabricado, por despachar";
            case "ENVIADO" -> "enviado";
            case "DEVOLUCION" -> "devuelto";
            case "ANULADA" -> "anulado";
            default -> status.toLowerCase(Locale.ROOT);
        };
    }

    private static String kioskName(Object name) {
        String n = String.valueOf(name);
        return n.startsWith("CUEROGLAM ") ? "Kiosco " + n.substring("CUEROGLAM ".length()) : n;
    }

    private static String days(Object value) {
        if (value == null) {
            return "?";
        }
        double d = ((Number) value).doubleValue();
        long r = Math.round(Math.ceil(d));
        return r <= 1 ? "1 día" : r + " días";
    }

    private static String pct(long part, long total) {
        if (total == 0) {
            return "0 %";
        }
        return BigDecimal.valueOf(part * 100.0 / total).setScale(0, RoundingMode.HALF_UP) + " %";
    }

    private static String money(BigDecimal value) {
        return WaKioskRemarketingService.money(value);
    }

    private static boolean isUrl(Object value) {
        return value != null && value.toString().startsWith("http");
    }

    private static String singular(String word) {
        String w = word.trim();
        return w.length() > 4 && (w.endsWith("s") || w.endsWith("S")) ? w.substring(0, w.length() - 1) : w;
    }

    private static String text(JsonNode args, String field) {
        JsonNode n = args == null ? null : args.get(field);
        if (n == null || n.isNull()) {
            return null;
        }
        String s = n.asText("").trim();
        return s.isEmpty() ? null : s;
    }

    private static String firstText(JsonNode args, String... fields) {
        for (String f : fields) {
            JsonNode n = args == null ? null : args.get(f);
            if (n != null && n.isArray() && !n.isEmpty()) {
                n = n.get(0);
            }
            if (n != null && !n.isNull() && !n.asText("").isBlank()) {
                return n.asText().trim();
            }
        }
        return null;
    }

    private static JsonNode firstNode(JsonNode args, String... fields) {
        for (String f : fields) {
            JsonNode n = args == null ? null : args.get(f);
            if (n != null && !n.isNull()) {
                return n;
            }
        }
        return null;
    }

    private static BigDecimal number(JsonNode args, String field) {
        JsonNode n = args == null ? null : args.get(field);
        if (n == null || n.isNull()) {
            return null;
        }
        if (n.isNumber()) {
            return n.decimalValue();
        }
        try {
            String s = n.asText("").replaceAll("[^0-9.]", "");
            return s.isEmpty() ? null : new BigDecimal(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static Map<String, Object> prop(String type, String description) {
        return Map.of("type", type, "description", description);
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", "object");
        s.put("properties", properties);
        if (!required.isEmpty()) {
            s.put("required", required);
        }
        return s;
    }
}
