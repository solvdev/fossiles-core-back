package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.response.TaxpayerLookupResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.FelReceptorLookupService;
import com.fossiles.fossilescorebackend.application.service.KioskPosService;
import com.fossiles.fossilescorebackend.application.util.KioscoInventoryInitRules;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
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

    static final int MAX_PHOTOS_PER_ANSWER = 10;
    /** Fotos de otros lados de un producto por respuesta: suficientes para verlo completo sin llenarle el chat. */
    static final int MAX_SIDES = 5;
    private static final int MAX_GROUPS = 60;
    private static final String NORM = "LOWER(TRANSLATE(%s, 'ÁÉÍÓÚÜÑáéíóúüñ', 'AEIOUUNaeiouun'))";
    /** Días (con decimales) entre la compra y el despacho; sirve igual si las columnas son date o timestamp. */
    private static final String DAYS_TO_DISPATCH = "EXTRACT(EPOCH FROM (CAST(dispatched_at AS timestamp) "
            + "- CAST(CAST(sale_date AS date) AS timestamp))) / 86400.0";
    /** Para quién, como lo dice el cliente: cinchos de niño con «caballero» = niño, con «dama» = niña. */
    private static final String AUDIENCE_LABEL = "(CASE WHEN COALESCE(p.cincho_for_kids, false) THEN "
            + "(CASE UPPER(COALESCE(p.audience_category, '')) WHEN 'DAMA' THEN 'niña' WHEN 'CABALLERO' THEN 'niño' "
            + "ELSE 'niño o niña' END) ELSE LOWER(p.audience_category) END)";
    private static final long BRANDS_TTL_MS = 10 * 60 * 1000L;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final WaSettingsService settings;
    private final WaInfoTopicService infoTopics;
    private final WaProductPhotoService productPhotos;
    private final FelReceptorLookupService felReceptor;
    private final WaBotRuleService botRules;
    private final AiChatClient ai;
    private final WaAiUsageService aiUsage;
    /** Diferido: KioskPosService ya depende de servicios de WhatsApp. */
    private final ObjectProvider<KioskPosService> kioskPos;

    /** Qué hacer cuando el producto no tiene foto: decirlo y mostrar parecidos, no prometerla ni repetir lo mismo. */
    private static final String NO_PHOTO_HINT = " Dile claro al cliente que de ese modelo todavía no tienes foto (sin «mira», «aquí tienes» ni 👇) y, en esta "
                    + "misma respuesta, muéstrale modelos parecidos que sí tienen foto con mostrar_catalogo de esa categoría "
                    + "(con el color si ya lo dijo). No repitas solo precio y colores.";

    private volatile List<String> brands;
    private volatile String brandRegex;
    private volatile long brandsLoadedAt;

    /** Estado de una respuesta: a quién se contesta, fotos por enviar, paso a asesor y bitácora para el probador. */
    public static class Session {
        final Long contactId;
        final String phone;
        final List<Photo> photos = new ArrayList<>();
        /** Textos fijos que salen solos después de la respuesta (p. ej. las cuentas para el depósito), tal cual. */
        final List<String> followUps = new ArrayList<>();
        final List<Map<String, Object>> trace = new ArrayList<>();
        boolean handoff;
        String handoffReason;
        /** Colores que pidió ver y que todavía no tienen foto (en este turno sale la de referencia). */
        final Set<String> noPhotoColors = new LinkedHashSet<>();
        /** Resumen del pedido que dejó listo el bot (registrar_pedido), para que el asesor lo confirme. */
        String order;
        /** El mismo pedido con productos, colores y tallas ya resueltos contra el sistema (para crear la venta). */
        BotOrder orderDraft;
        /** Catálogo nativo de WhatsApp (productos ya sincronizados al catálogo de Meta); va antes que el menú. */
        NativeCatalog nativeCatalog;
        /** Enlace de la última foto que mandó el cliente (para identificar_producto_de_foto); null si no hay. */
        String customerPhoto;
        /**
         * Si el último mensaje del bot fue la pregunta «el NIT … está a nombre de …» y el cliente contestó que sí: ese
         * mensaje del bot. Así el pedido se registra aunque la IA olvide mandar nit_confirmado.
         */
        String nitQuestionAnswered;

        public void nitQuestionAnswered(String botQuestion) {
            this.nitQuestionAnswered = botQuestion;
        }

        public void customerPhoto(String url) {
            this.customerPhoto = url;
        }

        public NativeCatalog nativeCatalog() {
            return nativeCatalog;
        }


        public Set<String> noPhotoColors() {
            return noPhotoColors;
        }

        /** El candado de la respuesta pasa el chat a una persona (prometió algo que el bot no puede hacer). */
        public void forceHandoff(String reason) {
            handoff = true;
            if (handoffReason == null) {
                handoffReason = reason;
            }
        }

        public String order() {
            return order;
        }

        public BotOrder orderDraft() {
            return orderDraft;
        }

        public Session(Long contactId, String phone) {
            this.contactId = contactId;
            this.phone = phone;
        }

        public List<Photo> photos() {
            return photos;
        }

        public List<String> followUps() {
            return followUps;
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

    /** Un producto del pedido, ya buscado en el sistema (precio de hoy, con descuento si tiene). */
    public record BotOrderItem(long productId, String code, String name, Long colorId, String colorName, String size,
                               int quantity, BigDecimal unitPrice) {
    }

    /** paymentMethod: CONTRA_ENTREGA, DEPOSITO o VISALINK. shipping sigue la regla de ventas en línea (Q30 / Q15). */
    /** nitStatus: CF, VERIFICADO (la SAT lo encontró y el cliente confirmó el nombre) o SIN_VERIFICAR (no se pudo consultar). */
    public record BotOrder(String paymentMethod, String customerName, String address, String department, String directions,
                           String phone, String phone2, String nit, String email, boolean giftWrap, String notes,
                           List<BotOrderItem> items, BigDecimal net, BigDecimal shipping, String invoiceName,
                           String nitStatus, String promotionName, BigDecimal promotionDiscount) {
        public BigDecimal total() {
            return net.add(shipping);
        }
    }

    /** Catálogo nativo de WhatsApp: encabezado y secciones con los productos (retailerId = código en el catálogo de Meta). */
    public record NativeCatalog(String header, List<NativeSection> sections) {
        public List<NativeItem> items() {
            return sections.stream().flatMap(sec -> sec.items().stream()).toList();
        }
    }

    public record NativeSection(String title, List<NativeItem> items) {
    }

    /** label, price e imageUrl son para la bitácora y el historial; a Meta solo va retailerId. */
    public record NativeItem(String retailerId, String label, String price, String imageUrl) {
    }

    public record Row(String id, String title, String description) {
    }

    // ------------------------------------------------------------------ definiciones

    public List<AiChatClient.ToolDef> definitions() {
        if (!settings.getBool(WaSettingsService.AI_VISION_ENABLED)) {
            return baseDefinitions();
        }
        List<AiChatClient.ToolDef> all = new ArrayList<>(baseDefinitions());
        all.add(new AiChatClient.ToolDef("identificar_producto_de_foto",
                "Compara la ÚLTIMA foto que mandó el cliente con las fotos del catálogo y dice qué producto es o cuáles se "
                        + "le parecen más. Úsala cuando el cliente manda la foto o captura de un producto y quiere ese, su "
                        + "precio o saber si lo tienen. Mira tú primero la foto y pasa la categoría que ves.",
                schema(Map.of(
                        "categoria", prop("string", "Categoría que se ve en la foto: CINCHOS, BILLETERAS, BOLSOS, MANOS LIBRES, MARICONERAS, LLAVEROS…"),
                        "para", prop("string", "CABALLERO, DAMA, UNISEX, NIÑO o NIÑA, solo si se nota en la foto."),
                        "texto", prop("string", "Solo si en la foto se LEE el nombre o el código del producto.")),
                        List.of("categoria"))));
        return all;
    }

    private List<AiChatClient.ToolDef> baseDefinitions() {
        return List.of(
                new AiChatClient.ToolDef("buscar_productos",
                        "Busca en el catálogo de Fossiles (productos activos con precio). Agrupa por nombre: cada línea trae "
                                + "categoría, códigos, rango de precio, en cuántos kioscos hay y si tiene foto. "
                                + "Sin texto ni categoría devuelve el resumen por categoría. Úsala para catálogos, precios y "
                                + "«qué tienen de…».",
                        schema(Map.of(
                                "texto", prop("string", "Lo que busca el cliente: estilo, nombre o código (p. ej. «cincho casual», «Adriano», «L-38»)."),
                                "categoria", prop("string", "Categoría, p. ej. CINCHOS, BILLETERAS, BOLSOS, MANOS LIBRES, MARICONERAS, LLAVEROS."),
                                "para", prop("string", "CABALLERO, DAMA, UNISEX, NIÑO o NIÑA."),
                                "precio_min", prop("number", "Precio mínimo en quetzales."),
                                "precio_max", prop("number", "Precio máximo en quetzales.")), List.of())),
                new AiChatClient.ToolDef("ver_producto",
                        "Detalle de un producto por su nombre (como lo dice el cliente) o código: precio, descuento, foto, "
                                + "colores y tallas en que se fabrica, MEDIDAS del producto (alto, ancho y fondo de un bolso, "
                                + "billetera, mochila, maletín…) y kioscos que lo tienen. Úsala cuando pregunten cuánto mide "
                                + "o de qué tamaño es un producto. "
                                + "Si el nombre coincide con varios productos, los lista para que preguntes cuál.",
                        schema(Map.of("producto", prop("string", "Nombre como lo escribe el cliente (p. ej. «billetera Giorgio», "
                                + "«el Bob») o código (p. ej. B-56).")), List.of("producto"))),
                new AiChatClient.ToolDef("enviar_fotos",
                        "Envía al cliente por WhatsApp la foto de cada producto, con nombre y precio. Acepta el nombre tal como "
                                + "lo dice el cliente (no hace falta el código). Cada foto va en su propio mensaje justo después de "
                                + "tu texto. Si un nombre coincide con varios productos, te dice cuáles para "
                                + "que preguntes. Con «color» manda la foto de ese color si ya está cargada. Con «lado» manda "
                                + "más fotos del mismo producto (por dentro, por atrás, de lado…). Máximo "
                                + MAX_PHOTOS_PER_ANSWER + " fotos por respuesta.",
                        schema(Map.of("productos", Map.of("type", "array", "items", Map.of("type", "string"),
                                "description", "Nombres o códigos, p. ej. [\"billetera Giorgio\", \"cincho Bob\"]."),
                                "color", prop("string", "Color que pidió el cliente (opcional), p. ej. «café»."),
                                "lado", prop("string", "Solo si pide verlo por otro lado o más fotos: dentro, atras, frente, "
                                        + "lado, detalle, uso (cómo se ve puesto) o todos. Incluye también el color del que "
                                        + "están hablando.")),
                                List.of("productos"))),
                new AiChatClient.ToolDef("mostrar_catalogo",
                        "Manda fotos de productos que coinciden (categoría, para quién, estilo, color o precio): cada foto "
                                + "llega en su propio mensaje con nombre y precio, después de tu texto. Úsala cuando pidan "
                                + "opciones, «qué tienen de…», «muéstrame billeteras» o «uno de cada uno» (una vez por tipo). "
                                + "Sin filtros no manda fotos: devuelve las categorías para que preguntes qué busca.",
                        schema(Map.of(
                                "texto", prop("string", "Estilo, nombre o color que busca (p. ej. «billetera de dama», «café»)."),
                                "categoria", prop("string", "Categoría, p. ej. CINCHOS, BILLETERAS, BOLSOS, MANOS LIBRES, MARICONERAS, LLAVEROS."),
                                "para", prop("string", "CABALLERO, DAMA, UNISEX, NIÑO o NIÑA."),
                                "precio_min", prop("number", "Precio mínimo en quetzales."),
                                "precio_max", prop("number", "Precio máximo en quetzales."),
                                "cantidad", prop("number", "Cuántas fotos (1 a " + CATALOG_MAX_PHOTOS + "; si no lo dice, "
                                        + CATALOG_DEFAULT_PHOTOS + ")."),
                                "omitir", Map.of("type", "array", "items", Map.of("type", "string"), "description",
                                        "Nombres que ya le mostraste en esta conversación, para mandarle otros cuando pide más.")),
                                List.of())),
                new AiChatClient.ToolDef("enlace_categoria",
                        "Enlace de la página web (fossilescorp.com) donde el cliente ve TODOS los productos de una categoría "
                                + "con foto y precio. Úsala cuando pida un tipo de producto en general («¿tienen bolsos?», "
                                + "«quiero ver billeteras», «qué cinchos hay») sin nombrar un producto ni un estilo o color "
                                + "concreto: mandas el enlace en vez de un listado. No manda fotos.",
                        schema(Map.of(
                                "categoria", prop("string", "Categoría, p. ej. BOLSOS, BILLETERAS, CINCHOS, MALETINES."),
                                "para", prop("string", "CABALLERO, DAMA, NIÑO o NIÑA, si lo dijo.")),
                                List.of("categoria"))),
                new AiChatClient.ToolDef("ver_colores",
                        "Colores de un producto: manda la foto de cada color que ya esté cargada, cada una en su propio "
                                + "mensaje (si ninguno tiene, la foto de referencia). Úsala cuando pregunten «¿en qué colores "
                                + "viene?» o elijan un producto de los que le mostraste. NO la uses si el cliente ya dijo qué "
                                + "color quiere: para eso es enviar_fotos con ese color (solo ese).",
                        schema(Map.of("producto", prop("string", "Nombre como lo dice el cliente o código.")),
                                List.of("producto"))),
                new AiChatClient.ToolDef("formas_pago_y_envio",
                        "Formas de pago, paqueterías y costo de envío que se usan en las ventas en línea, y cuántos días tarda "
                                + "en despacharse un pedido, según los pedidos reales recientes. Solo para cuando va a comprar o pregunta cuándo le llega.",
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
                new AiChatClient.ToolDef("promociones_vigentes",
                        "Promociones vigentes hoy: las que aplican al comprar en línea (por este chat o la página) y las "
                                + "que son solo de kioscos (nombre, descuento, fechas y en qué kioscos), más los productos con "
                                + "precio rebajado. Úsala si preguntan por ofertas, descuentos o promociones.",
                        schema(Map.of(), List.of())),
                new AiChatClient.ToolDef("cotizar",
                        "Calcula cuánto le sale al cliente: precio de cada producto (con descuento si tiene), la promoción "
                                + "de venta en línea vigente si aplica, subtotal, envío "
                                + "más común y total aproximado. Si el cliente tiene un pedido que todavía no se despacha, no "
                                + "suma otro envío. Úsala cuando pregunte «cuánto sería todo» o antes de registrar un pedido.",
                        schema(Map.of("productos", Map.of("type", "array", "description", "Productos y cantidades.",
                                "items", Map.of("type", "object", "properties", Map.of(
                                        "producto", prop("string", "Nombre o código."),
                                        "cantidad", prop("integer", "Cantidad, 1 si no la dice.")),
                                        "required", List.of("producto")))), List.of("productos"))),
                new AiChatClient.ToolDef("recomendar",
                        "Sugerencias a partir de un producto: alternativas parecidas (misma categoría y precio cercano, con "
                                + "existencia) y productos que combinan con él. Úsala para «qué me recomiendas», «algo parecido» o "
                                + "«algo más barato».",
                        schema(Map.of("producto", prop("string", "Nombre o código del producto de referencia.")),
                                List.of("producto"))),
                new AiChatClient.ToolDef("mas_vendidos",
                        "Los productos que más se venden (últimos 90 días), solo nombres y precios, sin cifras de venta. "
                                + "Filtra por categoría o para quién. Úsala para «qué es lo más pedido» o para recomendar regalos.",
                        schema(Map.of(
                                "categoria", prop("string", "Categoría, p. ej. CINCHOS o BILLETERAS."),
                                "para", prop("string", "CABALLERO, DAMA, UNISEX, NIÑO o NIÑA.")), List.of())),
                new AiChatClient.ToolDef("registrar_pedido",
                        "Registra el pedido cuando el cliente ya decidió y te dio sus datos. El pedido queda REGISTRADO, "
                                + "no confirmado: lo confirma un asesor (en depósito y VisaLink, cuando valida el número del "
                                + "pago) y el sistema le avisa al cliente. Si falta un dato, color o talla, te dice qué "
                                + "preguntar. Lo que le digas al cliente sale del resultado. Si el cliente tiene un pedido "
                                + "que todavía no se despacha, lo nuevo va en ese mismo envío sin cobrar otro, y el nombre, "
                                + "la dirección, el NIT y la forma de pago que no mandes se toman de ese pedido.",
                        schema(Map.ofEntries(
                                Map.entry("nombre", prop("string", "Nombre completo de quien recibe.")),
                                Map.entry("productos", Map.of("type", "array", "description",
                                        "Cada producto que pidió, con el color y la talla que eligió.",
                                        "items", Map.of("type", "object", "properties", Map.of(
                                                "producto", prop("string", "Nombre o código del producto."),
                                                "color", prop("string", "Color que eligió."),
                                                "talla", prop("string", "Talla (solo cinchos)."),
                                                "cantidad", prop("integer", "Cantidad, 1 si no la dice.")),
                                                "required", List.of("producto")))),
                                Map.entry("direccion", prop("string", "Dirección exacta de entrega.")),
                                Map.entry("departamento", prop("string", "Municipio y departamento.")),
                                Map.entry("indicaciones", prop("string", "Referencias para encontrar la dirección.")),
                                Map.entry("telefono", prop("string", "Celular 1, solo el número de 8 dígitos. Si dice "
                                        + "«este», «el mismo», «de aquí» o no lo da, déjalo vacío: se usa el de este WhatsApp.")),
                                Map.entry("telefono2", prop("string", "Celular 2 (opcional), solo el número.")),
                                Map.entry("nit", prop("string", "NIT para la factura o CF.")),
                                Map.entry("nit_confirmado", prop("boolean",
                                        "true solo cuando el cliente ya confirmó que la factura va al nombre que dio la SAT.")),
                                Map.entry("correo", prop("string", "Correo para la factura.")),
                                Map.entry("forma_pago", Map.of("type", "string",
                                        "enum", List.of("CONTRA_ENTREGA", "DEPOSITO", "VISALINK"),
                                        "description", "Contra entrega (efectivo al recibir), depósito/transferencia o tarjeta por VisaLink.")),
                                Map.entry("empaque_regalo", prop("string", "Sí o No.")),
                                Map.entry("envio_aparte", prop("boolean",
                                        "true solo si el cliente pide que esto NO vaya junto con su pedido anterior (otra dirección u otra persona).")),
                                Map.entry("notas", prop("string", "Cualquier otro detalle."))),
                                List.of("productos"))),
                new AiChatClient.ToolDef("info_tienda",
                        "Texto y fotos de un tema de la tienda (los temas están en TEMAS DE LA TIENDA: guía de tallas, "
                                + "términos y condiciones, cuentas para depósito…). La guía de tallas es SOLO de cinchos: "
                                + "para las medidas o el tamaño de otro producto usa ver_producto. Las fotos del tema se mandan solas después "
                                + "de tu respuesta: no las describas ni repitas su contenido, solo di que ahí van.",
                        schema(Map.of("tema", prop("string", "Título del tema, p. ej. «Guía de tallas».")), List.of("tema"))),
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
                case "enviar_fotos" -> queuePhotos(session, firstNode(args, "productos", "codigos", "producto", "codigo", "nombre"),
                        text(args, "color"), text(args, "lado"));
                case "mostrar_catalogo" -> showCatalog(session, text(args, "texto"), text(args, "categoria"), text(args, "para"),
                        number(args, "precio_min"), number(args, "precio_max"), number(args, "cantidad"), args.get("omitir"));
                case "enlace_categoria" -> categoryLink(session, firstText(args, "categoria", "texto"), text(args, "para"));
                case "ver_colores" -> showColors(session, firstText(args, "producto", "codigo", "nombre"));
                case "formas_pago_y_envio" -> paymentAndShipping();
                case "buscar_kioscos" -> kiosks(text(args, "lugar"), firstText(args, "producto", "codigo"));
                case "pedidos_del_cliente" -> customerOrders(session);
                case "promociones_vigentes" -> promotions();
                case "cotizar" -> quote(session, firstNode(args, "productos", "producto"));
                case "recomendar" -> recommend(firstText(args, "producto", "codigo", "nombre"));
                case "mas_vendidos" -> bestSellers(text(args, "categoria"), text(args, "para"));
                case "registrar_pedido" -> registerOrder(session, args);
                case "info_tienda" -> storeTopic(session, firstText(args, "tema", "titulo", "nombre"));
                case "identificar_producto_de_foto" -> identifyFromPhoto(session, text(args, "texto"), text(args, "categoria"),
                        text(args, "para"));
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

    // ------------------------------------------------------------------ catálogo (fotos separadas) y fotos por color

    /** Fotos de mostrar_catalogo: cada una va en su propio mensaje, con nombre y precio. */
    static final int CATALOG_DEFAULT_PHOTOS = 4;
    static final int CATALOG_MAX_PHOTOS = 6;
    /** Límites del catálogo nativo de WhatsApp (product_list). */
    static final int NATIVE_MAX_PRODUCTS = 30;
    static final int NATIVE_MAX_SECTIONS = 10;

    /**
     * mostrar_catalogo: fotos de los productos que coinciden (agrupados por nombre), cada una en su mensaje. Sin filtros
     * solo devuelve las categorías para que la IA pregunte. Si hay catálogo de Meta configurado, arma también el
     * catálogo nativo de WhatsApp, que sale en lugar de las fotos.
     */
    String showCatalog(Session session, String text, String category, String audience, BigDecimal minPrice, BigDecimal maxPrice,
                       BigDecimal amount, JsonNode skip) {
        boolean noFilters = isBlank(text) && category == null && audience == null && minPrice == null && maxPrice == null;
        if (noFilters) {
            return categorySummary() + "\nNo se mandaron fotos. Pregúntale en una línea qué busca (billetera, bolso, cincho…) "
                    + "y para quién, y luego usa mostrar_catalogo con eso.";
        }
        List<Map<String, Object>> found = searchRows(text, category, audience, minPrice, maxPrice, 60);
        if (found.isEmpty()) {
            return "No hay productos que coincidan; no se mandaron fotos. Ofrece alternativas con buscar_productos.";
        }
        Set<String> omit = new LinkedHashSet<>();
        if (skip != null && skip.isArray()) {
            skip.forEach(n -> omit.add(WaChatbotService.plain(n.asText(""))));
        }
        int want = amount == null ? CATALOG_DEFAULT_PHOTOS : Math.max(1, Math.min(CATALOG_MAX_PHOTOS, amount.intValue()));
        String title = !isBlank(text) ? titleCase(text) : category != null ? titleCase(category) : "Nuestros estilos";
        session.nativeCatalog = nativeCatalog(title, found);

        List<String> sent = new ArrayList<>();
        int available = 0;
        for (Map<String, Object> r : found) {
            String name = String.valueOf(r.get("name"));
            String plainName = WaChatbotService.plain(name);
            if (omit.stream().anyMatch(o -> !o.isBlank() && (plainName.contains(o) || o.contains(plainName)))) {
                continue;
            }
            String url = (String) r.get("image_url");
            if (url == null) {
                continue;
            }
            available++;
            if (sent.size() >= want || session.photos.size() >= MAX_PHOTOS_PER_ANSWER
                    || session.photos.stream().anyMatch(ph -> ph.url().equals(url))) {
                continue;
            }
            BigDecimal min = (BigDecimal) r.get("min_price");
            String price = captionPrice(r.get("min_id"),
                    r.get("min_discount") instanceof BigDecimal d ? money(d) + " (oferta)" : money(min));
            String code = String.valueOf(r.get("codes")).split(",")[0].trim();
            session.photos.add(new Photo(code, url, photoCaption(name, null, price)));
            sent.add(WaMenuImageService.display(titleCase(name)));
        }
        if (session.nativeCatalog != null) {
            List<String> names = session.nativeCatalog.items().stream().map(NativeItem::label).toList();
            return "Se enviará el catálogo de WhatsApp (tarjetas con foto y precio que el cliente toca) con " + names.size()
                    + " productos: " + String.join(", ", names) + ". Tu texto va dentro del catálogo: una sola línea con una "
                    + "pregunta, sin repetir nombres ni precios.";
        }
        if (sent.isEmpty()) {
            return "No hay fotos de esos productos (o ya se las mostraste todas). Si hay, menciona hasta 3 por nombre y "
                    + "precio, uno por línea con un emoji; si no, ofrece otro estilo.";
        }
        int more = available - sent.size();
        return "Se enviarán " + sent.size() + " fotos, cada una en su propio mensaje con nombre y precio: "
                + String.join(", ", sent) + "."
                + (more > 0 ? " Hay " + more + " estilos más con foto; si pide más, usa mostrar_catalogo con «omitir» "
                + "los que ya vio." : "")
                + " Tu texto va ANTES de las fotos: una sola línea (p. ej. «Mira estas billeteras de dama 👇 ¿Cuál te "
                + "gusta?»), sin repetir nombres ni precios.";
    }

    /** «Billetera Aldo · Café · Q 355.00»: leyenda de cada foto. */
    static String photoCaption(Object name, String color, String price) {
        return WaMenuImageService.display(titleCase(name)) + (color == null ? "" : " · " + color) + " · " + price;
    }

    /**
     * Catálogo nativo con los grupos encontrados: por cada nombre, el primer código que ya está en el catálogo de Meta.
     * null si no hay catálogo configurado o ningún producto está sincronizado (entonces sale el menú con fotos).
     */
    private NativeCatalog nativeCatalog(String title, List<Map<String, Object>> found) {
        if (settings.get(WaSettingsService.CATALOG_ID).isBlank()) {
            return null;
        }
        Set<String> synced = syncedIds();
        if (synced.isEmpty()) {
            return null;
        }
        Map<String, List<NativeItem>> byCategory = new LinkedHashMap<>();
        int count = 0;
        for (Map<String, Object> r : found) {
            if (count >= NATIVE_MAX_PRODUCTS) {
                break;
            }
            String code = null;
            for (String c : String.valueOf(r.get("codes")).split(",\\s*")) {
                if (synced.contains(c.trim())) {
                    code = c.trim();
                    break;
                }
            }
            String cat = cut(titleCase(r.get("category")), 24);
            if (code == null || (!byCategory.containsKey(cat) && byCategory.size() >= NATIVE_MAX_SECTIONS)) {
                continue;
            }
            BigDecimal min = (BigDecimal) r.get("min_price");
            String price = captionPrice(r.get("min_id"),
                    r.get("min_discount") instanceof BigDecimal d ? "Oferta " + money(d) : money(min));
            byCategory.computeIfAbsent(cat, k -> new ArrayList<>())
                    .add(new NativeItem(code, titleCase(r.get("name")), price, (String) r.get("image_url")));
            count++;
        }
        if (byCategory.isEmpty()) {
            return null;
        }
        List<NativeSection> sections = new ArrayList<>();
        byCategory.forEach((cat, list) -> sections.add(new NativeSection(cat, list)));
        return new NativeCatalog(cut(WaMenuImageService.display(title), 60), sections);
    }

    /** Códigos que ya se mandaron al catálogo de Meta (los guarda {@link WaCatalogSyncService}). */
    Set<String> syncedIds() {
        Set<String> out = new LinkedHashSet<>();
        for (String c : settings.get(WaSettingsService.CATALOG_SYNCED_IDS).split(",")) {
            if (!c.isBlank()) {
                out.add(c.trim());
            }
        }
        return out;
    }

    /**
     * Productos para el catálogo de Meta: los mismos que el bot puede ofrecer (activos, sin marcas de terceros, sin
     * cinchos Z ni lo que es solo de Entrecueros) y que tienen foto, porque Meta no acepta productos sin imagen.
     */
    public List<Map<String, Object>> catalogFeed() {
        return jdbc.queryForList("SELECT p.code, " + pname() + " AS name, p.sale_price, p.discounted_price, p.image_url, "
                + "COALESCE(c.name, 'Otros') AS category, " + AUDIENCE_LABEL + " AS audience_label FROM product p "
                + "LEFT JOIN product_category c ON c.id = p.category_id WHERE " + active()
                + " AND p.image_url LIKE 'http%' AND p.code IS NOT NULL ORDER BY p.code");
    }

    /** «B-14» → «Billetera Aldo», para que lo que el cliente pide desde el catálogo de WhatsApp se lea con nombre. */
    public String productLabel(String code) {
        if (code == null || code.isBlank()) {
            return "";
        }
        List<String> names = jdbc.queryForList("SELECT " + pname() + " FROM product p WHERE UPPER(p.code) = UPPER(?) LIMIT 1",
                String.class, code.trim());
        return names.isEmpty() ? code : WaMenuImageService.display(titleCase(names.get(0)));
    }

    /**
     * ver_colores: colores en que se fabrica un producto y la foto de cada color que ya esté cargada (wa_product_photo).
     * Si ningún color tiene foto, manda la foto de referencia del producto.
     */
    String showColors(Session session, String codeOrName) {
        if (codeOrName == null) {
            return "Indica el producto.";
        }
        List<Map<String, Object>> products = findProducts(codeOrName);
        if (products.isEmpty()) {
            return "No encontré un producto activo con «" + codeOrName + "». Usa buscar_productos.";
        }
        String ambiguous = ambiguity(codeOrName, products);
        if (ambiguous != null) {
            return ambiguous;
        }
        Map<String, Object> first = products.get(0);
        String name = titleCase(first.get("name"));
        String price = captionPrice(first.get("id"), money((BigDecimal) first.get("sale_price")));
        List<Long> ids = products.stream().map(p -> ((Number) p.get("id")).longValue()).toList();
        List<Map<String, Object>> photos = productPhotos.photosOf(ids);

        // Colores: los que se fabrican + los que ya tienen foto cargada (por si Marketing subió uno extra).
        Map<String, String> colors = new LinkedHashMap<>();
        for (String c : productionColors(first)) {
            colors.put(WaChatbotService.plain(c), c);
        }
        for (Map<String, Object> ph : photos) {
            if (ph.get("color_name") != null) {
                colors.putIfAbsent(WaChatbotService.plain(ph.get("color_name").toString()), titleCase(ph.get("color_name")));
            }
        }
        List<String> withPhoto = new ArrayList<>();
        List<String> withoutPhoto = new ArrayList<>();
        for (Map.Entry<String, String> color : colors.entrySet()) {
            Map<String, Object> photo = photos.stream()
                    .filter(ph -> ph.get("color_name") != null
                            && WaChatbotService.plain(ph.get("color_name").toString()).equals(color.getKey()))
                    .findFirst().orElse(null);
            if (photo != null && session.photos.size() < MAX_PHOTOS_PER_ANSWER) {
                session.photos.add(new Photo(String.valueOf(first.get("code")), String.valueOf(photo.get("image_url")),
                        photoCaption(name, color.getValue(), price)));
                withPhoto.add(color.getValue());
            } else {
                withoutPhoto.add(color.getValue());
            }
        }
        StringBuilder sb = new StringBuilder(name).append(" (").append(price).append(").");
        String rules = " No hables de bodega, existencias ni de si se fabrica.";
        if (!withPhoto.isEmpty()) {
            sb.append(" Se enviarán ").append(withPhoto.size()).append(withPhoto.size() == 1 ? " foto" : " fotos, una por color,")
                    .append(" cada una en su propio mensaje con el nombre del color: ").append(String.join(", ", withPhoto)).append('.');
            if (!withoutPhoto.isEmpty()) {
                sb.append(" También se hace en ").append(String.join(", ", withoutPhoto))
                        .append(" (sin foto todavía): menciónalos en pocas palabras solo si pregunta por otro color.");
            }
            if (photos.size() > withPhoto.size()) {
                sb.append(" Hay más fotos de otros lados: solo si las pide, enviar_fotos con «color» y «lado».");
            }
            return sb.append(" Tu texto va antes de las fotos: una línea con nombre, precio y una pregunta (p. ej. «La ")
                    .append(WaMenuImageService.display(name)).append(" está en ").append(price)
                    .append(" 💼 ¿Cuál color te gusta?»). No enumeres los colores que van en las fotos.").append(rules).toString();
        }
        sb.append(colors.isEmpty() ? " No tiene colores registrados." : " Colores: " + String.join(", ", colors.values()) + ".");
        String general = photos.stream().filter(ph -> ph.get("color_name") == null)
                .map(ph -> String.valueOf(ph.get("image_url"))).findFirst()
                .orElse(isUrl(first.get("image_url")) ? String.valueOf(first.get("image_url")) : null);
        if (general != null && session.photos.size() < MAX_PHOTOS_PER_ANSWER) {
            session.photos.add(new Photo(String.valueOf(first.get("code")), general, photoCaption(name, null, price)));
            sb.append(" Se enviará la foto de referencia del producto (todavía no hay fotos por color).");
        } else {
            sb.append(" No hay fotos cargadas.").append(NO_PHOTO_HINT);
        }
        return sb.append(" Tu texto va antes de la foto: una o dos líneas con nombre, precio y los colores UNA sola vez, y ")
                .append("una pregunta.").append(rules).toString();
    }

    /**
     * Fotos de un color, la portada primero. Busca el color exacto («café») y, si no hay, uno que lo contenga («café medio
     * acabado flores»); en ese caso, solo las del primero que aparezca para no mezclar dos colores.
     */
    private static List<Map<String, Object>> photosOfColor(List<Map<String, Object>> photos, String color) {
        String wanted = WaChatbotService.plain(color);
        List<String> names = photos.stream().filter(ph -> ph.get("color_name") != null)
                .map(ph -> WaChatbotService.plain(ph.get("color_name").toString())).distinct().toList();
        String match = names.contains(wanted) ? wanted
                : names.stream().filter(n -> !wanted.isEmpty() && n.contains(wanted)).findFirst().orElse(null);
        return match == null ? List.of() : photos.stream().filter(ph -> ph.get("color_name") != null
                && WaChatbotService.plain(ph.get("color_name").toString()).equals(match)).toList();
    }

    /** Lado que pidió el cliente, como se guarda en la foto; TODOS si pide más fotos en general. */
    static String sideCode(String text) {
        String t = WaChatbotService.plain(text);
        if (t.contains("todo") || t.contains("otro") || t.contains("lados")) {
            return "TODOS";
        }
        if (t.contains("dentro") || t.contains("interior") || t.contains("abiert")) {
            return "DENTRO";
        }
        if (t.contains("atras") || t.contains("detras") || t.contains("reverso")) {
            return "ATRAS";
        }
        if (t.contains("frente") || t.contains("adelante")) {
            return "FRENTE";
        }
        if (t.contains("lado") || t.contains("costado")) {
            return "LADO";
        }
        if (t.contains("detalle") || t.contains("hebilla") || t.contains("cerca")) {
            return "DETALLE";
        }
        return t.contains("uso") || t.contains("puest") ? "USO" : "TODOS";
    }

    private static String sideLabel(Object side) {
        return switch (side == null ? "" : side.toString()) {
            case "FRENTE" -> "de frente";
            case "ATRAS" -> "por atrás";
            case "LADO" -> "de lado";
            case "DENTRO" -> "por dentro";
            case "DETALLE" -> "detalle";
            case "USO" -> "en uso";
            default -> null;
        };
    }

    /**
     * «¿Cómo es por dentro?», «más fotos»: los otros lados de un color. Si el lado pedido está marcado manda solo esos; si no,
     * manda todos menos la portada, que el cliente ya vio. Devuelve qué decirle a la IA, o null si no hay más fotos.
     */
    private String queueSides(Session session, List<Map<String, Object>> products, String color, String side) {
        Map<String, Object> p0 = products.get(0);
        List<Map<String, Object>> photos = productPhotos.photosOf(
                products.stream().map(p -> ((Number) p.get("id")).longValue()).toList());
        List<Map<String, Object>> general = photos.stream().filter(ph -> ph.get("color_name") == null).toList();
        List<Map<String, Object>> ofColor = color == null || color.isBlank() ? List.of() : photosOfColor(photos, color);
        if (ofColor.size() < 2 && (color == null || color.isBlank())) {
            // No dijo color: el que tenga más lados cargados.
            for (Map<String, Object> ph : photos) {
                if (ph.get("color_name") != null) {
                    List<Map<String, Object>> c = photosOfColor(photos, ph.get("color_name").toString());
                    if (c.size() > ofColor.size()) {
                        ofColor = c;
                    }
                }
            }
        }
        String code = sideCode(side);
        List<Map<String, Object>> all = new ArrayList<>(ofColor);
        all.addAll(general);
        List<Map<String, Object>> exact = ofColor.stream().filter(ph -> code.equals(ph.get("side"))).toList();
        if (exact.isEmpty()) {
            exact = general.stream().filter(ph -> code.equals(ph.get("side"))).toList();
        }
        List<Map<String, Object>> send = !exact.isEmpty() ? exact
                : all.stream().skip(ofColor.isEmpty() ? 0 : 1).toList();
        int before = session.photos.size();
        for (Map<String, Object> ph : send) {
            String url = String.valueOf(ph.get("image_url"));
            if (session.photos.size() >= MAX_PHOTOS_PER_ANSWER || session.photos.size() - before >= MAX_SIDES) {
                break;
            }
            if (session.photos.stream().anyMatch(x -> x.url().equals(url))) {
                continue;
            }
            String label = sideLabel(ph.get("side"));
            session.photos.add(new Photo(String.valueOf(p0.get("code")), url, WaMenuImageService.display(titleCase(p0.get("name")))
                    + (ph.get("color_name") == null ? "" : " · " + titleCase(ph.get("color_name")))
                    + (label == null ? "" : " · " + label)
                    + (ph.get("color_name") == null ? " (foto de referencia)" : "")));
        }
        int sent = session.photos.size() - before;
        if (sent == 0) {
            return null;
        }
        String name = p0.get("name") + (ofColor.isEmpty() ? "" : " en " + titleCase(ofColor.get(0).get("color_name")));
        return sent + (sent == 1 ? " foto más de " : " fotos más de ") + name + (exact.isEmpty() && !"TODOS".equals(code)
                ? " (no hay una marcada como la pidió; van los otros lados, dilo así)" : "");
    }

    /** Colores de un producto (para la pantalla de fotos por color). */
    public List<String> colorsOf(long productId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT p.id, p.cincho_type, p.cincho_for_kids, "
                + "COALESCE(c.name, 'sin categoría') AS category FROM product p "
                + "LEFT JOIN product_category c ON c.id = p.category_id WHERE p.id = ?", productId);
        return rows.isEmpty() ? List.of() : productionColors(rows.get(0));
    }

    private static String cut(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max - 1).trim() + "…";
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** Productos agrupados por nombre que coinciden con la búsqueda (lo usan buscar_productos y mostrar_catalogo). */
    private List<Map<String, Object>> searchRows(String text, String category, String audience, BigDecimal minPrice,
                                                 BigDecimal maxPrice, int limit) {
        Set<String> words = nameWords(text);
        String exactCode = text == null ? null : text.trim().toUpperCase(Locale.ROOT);
        if (words.isEmpty() && exactCode != null && exactCode.length() < 4) {
            exactCode = exactCode.isEmpty() ? null : exactCode;
        }
        List<Object> args = new ArrayList<>();
        StringBuilder score = new StringBuilder("0");
        for (String w : words) {
            score.append(" + CASE WHEN ").append(String.format(NORM, pname())).append(" LIKE ? OR ")
                    .append(String.format(NORM, "COALESCE(c.name, '')")).append(" LIKE ? OR LOWER(p.code) LIKE ? OR ")
                    .append(String.format(NORM, "COALESCE(p.cincho_type, '')")).append(" LIKE ? OR ")
                    .append(String.format(NORM, "COALESCE(" + AUDIENCE_LABEL + ", '')")).append(" LIKE ? OR ")
                    .append(colorText()).append(" LIKE ? THEN 1 ELSE 0 END");
            for (int i = 0; i < 6; i++) {
                args.add("%" + w + "%");
            }
        }
        if (exactCode != null) {
            score.append(" + CASE WHEN UPPER(p.code) = ? THEN 5 ELSE 0 END");
            args.add(exactCode);
        }
        StringBuilder where = new StringBuilder(active());
        if (category != null) {
            // Palabra por palabra y sin plural: «mano libre», «manos libres» y «MANOS LIBRES» dan la misma categoría.
            Set<String> categoryWords = nameWords(category);
            if (categoryWords.isEmpty()) {
                where.append(" AND ").append(String.format(NORM, "COALESCE(c.name, '')")).append(" LIKE ?");
                args.add("%" + WaChatbotService.plain(singular(category)) + "%");
            }
            for (String w : categoryWords) {
                where.append(" AND ").append(String.format(NORM, "COALESCE(c.name, '')")).append(" LIKE ?");
                args.add("%" + w + "%");
            }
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
        return jdbc.queryForList("WITH m AS (SELECT p.id, p.code, " + pname() + " AS name, p.sale_price, p.discounted_price, "
                + "p.image_url, " + AUDIENCE_LABEL + " AS audience_label, p.cincho_type, COALESCE(c.name, 'sin categoría') AS category, (" + score + ") AS score "
                + "FROM product p LEFT JOIN product_category c ON c.id = p.category_id WHERE " + where + ") "
                + "SELECT m.category, m.name, COUNT(*) AS n, STRING_AGG(m.code, ', ' ORDER BY m.code) AS codes, "
                + "MIN(m.sale_price) AS min_price, MAX(m.sale_price) AS max_price, "
                + "(ARRAY_AGG(m.id ORDER BY COALESCE(NULLIF(m.discounted_price, 0), m.sale_price), m.id))[1] AS min_id, "
                + "MIN(CASE WHEN m.discounted_price > 0 AND m.discounted_price < m.sale_price THEN m.discounted_price END) AS min_discount, "
                + "COUNT(*) FILTER (WHERE m.image_url LIKE 'http%') AS photos, "
                + "MIN(m.image_url) FILTER (WHERE m.image_url LIKE 'http%') AS image_url, MAX(m.audience_label) AS audience, MAX(m.cincho_type) AS style, "
                + "(SELECT COUNT(DISTINCT ks.location_id) FROM kiosco_stock ks JOIN locations l ON l.id = ks.location_id "
                + "WHERE ks.product_id = ANY(ARRAY_AGG(m.id)) AND ks.current_stock > 0 AND " + realKiosk() + ") AS kiosks, "
                + "MAX(m.score) AS score, COUNT(*) OVER () AS total_groups FROM m "
                + (hasText ? "WHERE m.score > 0 " : "")
                + "GROUP BY m.category, m.name ORDER BY MAX(m.score) DESC, m.category, m.name LIMIT " + limit, args.toArray());
    }

    String searchProducts(String text, String category, String audience, BigDecimal minPrice, BigDecimal maxPrice) {
        if (isBlank(text) && category == null && audience == null && minPrice == null && maxPrice == null) {
            return categorySummary();
        }
        List<Map<String, Object>> rows = searchRows(text, category, audience, minPrice, maxPrice, MAX_GROUPS);
        if (rows.isEmpty()) {
            return "No hay productos activos que coincidan. Resumen del catálogo para ofrecer alternativas:\n" + categorySummary();
        }
        StringBuilder sb = new StringBuilder("Productos que fabricamos, todos se pueden pedir (nombre; categoría; para; códigos; precio; kioscos; foto):");
        for (Map<String, Object> r : rows) {
            long n = ((Number) r.get("n")).longValue();
            BigDecimal min = (BigDecimal) r.get("min_price");
            BigDecimal max = (BigDecimal) r.get("max_price");
            sb.append("\n- ").append(r.get("name")).append("; ").append(r.get("category"));
            if (r.get("audience") != null) {
                sb.append("; para ").append(r.get("audience"));
            }
            if (r.get("style") != null) {
                sb.append("; estilo ").append(String.valueOf(r.get("style")).toLowerCase(Locale.ROOT));
            }
            sb.append("; ").append(n == 1 ? "código " : n + " códigos: ").append(WaChatbotService.shortCodes(String.valueOf(r.get("codes"))))
                    .append("; ").append(money(min));
            if (max != null && max.compareTo(min) != 0) {
                sb.append(" a ").append(money(max));
            }
            if (r.get("min_discount") instanceof BigDecimal d) {
                sb.append(" (con descuento desde ").append(money(d)).append(")");
            }
            PromoPrice promo = promoPrice(r.get("min_id"));
            if (promo != null) {
                sb.append("; con la promoción en línea «").append(promo.name()).append("»").append(promo.paymentNote())
                        .append(n == 1 ? ": " : ": desde ").append(money(promo.unit()));
            }
            long kiosks = ((Number) r.get("kiosks")).longValue();
            if (kiosks > 0) {
                sb.append("; en ").append(kiosks).append(kiosks == 1 ? " kiosco" : " kioscos");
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

    // ------------------------------------------------------------------ foto del cliente

    /** Fotos del catálogo contra las que se compara la del cliente en una sola consulta. */
    static final int PHOTO_CANDIDATES = 24;
    /** Claude pide imágenes pequeñas cuando van más de 20 en una consulta: con él se comparan menos. */
    static final int PHOTO_CANDIDATES_CLAUDE = 19;

    /**
     * identificar_producto_de_foto: busca los productos de la categoría que la IA vio en la foto y le pide a la IA, en
     * una consulta aparte, que compare la foto del cliente con las del catálogo. Así el bot nombra el producto por lo
     * que hay en el sistema y no por lo que le parece.
     */
    String identifyFromPhoto(Session session, String text, String category, String audience) {
        String photo = session.customerPhoto;
        if (photo == null || !settings.getBool(WaSettingsService.AI_VISION_ENABLED)) {
            return "No hay ninguna foto reciente del cliente para comparar. Pídele que la mande otra vez o que te diga "
                    + "qué busca.";
        }
        List<Map<String, Object>> found = searchRows(text, category, audience, null, null, 60);
        if (found.stream().noneMatch(r -> r.get("image_url") != null) && !isBlank(text)) {
            found = searchRows(null, category, audience, null, null, 60);
        }
        if (found.stream().noneMatch(r -> r.get("image_url") != null) && audience != null) {
            found = searchRows(null, category, null, null, null, 60);
        }
        boolean claude = "ANTHROPIC".equalsIgnoreCase(settings.get(WaSettingsService.AI_PROVIDER).trim());
        int max = claude ? PHOTO_CANDIDATES_CLAUDE : PHOTO_CANDIDATES;
        List<Map<String, Object>> candidates = new ArrayList<>();
        List<String> urls = new ArrayList<>(List.of(photo));
        for (Map<String, Object> r : found) {
            String url = (String) r.get("image_url");
            if (url == null || urls.contains(url) || candidates.size() >= max) {
                continue;
            }
            urls.add(url);
            candidates.add(r);
        }
        if (candidates.isEmpty()) {
            return "No hay productos con foto en esa categoría para comparar. No digas que no lo tienen: descríbele lo "
                    + "que ves y ofrece lo más parecido con mostrar_catalogo.";
        }
        StringBuilder question = new StringBuilder("La imagen 1 es la foto que mandó un cliente. Las demás son fotos del "
                + "catálogo de la tienda, en este orden:");
        for (int i = 0; i < candidates.size(); i++) {
            question.append("\nImagen ").append(i + 2).append(": ").append(titleCase(candidates.get(i).get("name")));
        }
        question.append("\n\n¿Cuál imagen del catálogo es el MISMO modelo que el producto de la foto del cliente (misma forma, "
                + "costuras, herraje y detalles; el color puede ser otro)? Responde SOLO con JSON, sin nada más: "
                + "{\"igual\": número de imagen o 0, \"parecidos\": [hasta 3 números de imagen, del más al menos parecido], "
                + "\"color\": \"color del producto del cliente\", \"se_ve\": \"qué hay en la foto del cliente, en pocas "
                + "palabras\"}. Pon «igual» solo si estás segura de que es el mismo modelo; si dudas, pon 0 y llena "
                + "«parecidos». Si la foto del cliente no es un producto (una boleta, una persona, otra cosa), pon igual 0 y "
                + "parecidos [].");
        AiChatClient.AiResult result = ai.look("Comparas fotos de artículos de cuero (cinchos, billeteras, bolsos). Eres "
                + "estricta: dos productos parecidos no son el mismo modelo.", question.toString(), urls);
        aiUsage.record("FOTO", session.contactId, result);
        JsonNode json = result.ok() ? jsonIn(result.text()) : null;
        if (json == null) {
            log.warn("Chatbot: no se pudo comparar la foto del cliente: {}", result.ok() ? result.text() : result.error());
            return "No se pudo comparar la foto con el catálogo. Guíate por lo que ves: muestra lo más parecido con "
                    + "mostrar_catalogo y pregúntale cuál es. No asegures qué modelo es.";
        }
        String seen = json.path("se_ve").asText("").trim();
        String color = json.path("color").asText("").trim();
        Map<String, Object> same = candidateAt(candidates, json.path("igual").asInt(0));
        List<String> similar = new ArrayList<>();
        for (JsonNode n : json.path("parecidos")) {
            Map<String, Object> r = candidateAt(candidates, n.asInt(0));
            if (r != null && r != same && similar.size() < 3) {
                similar.add(candidateLine(r));
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!seen.isEmpty()) {
            sb.append("En la foto del cliente se ve: ").append(seen).append(color.isEmpty() ? "" : " (color " + color + ")").append(".\n");
        }
        if (same != null) {
            sb.append("Coincide con: ").append(candidateLine(same)).append(". Dile cuál es, manda su foto con enviar_fotos")
                    .append(color.isEmpty() ? "" : " (color «" + color + "» si existe; revísalo con ver_colores)")
                    .append(" y pregúntale si es ese. El precio y los colores salen de ver_producto, no de la foto.");
            if (!similar.isEmpty()) {
                sb.append("\nOtros parecidos: ").append(String.join("; ", similar)).append('.');
            }
            return sb.toString();
        }
        if (!similar.isEmpty()) {
            return sb.append("No hay uno que sea idéntico con seguridad. Los más parecidos del catálogo: ")
                    .append(String.join("; ", similar)).append(". No asegures que es el mismo: dile que estos son los más "
                            + "parecidos, manda sus fotos con enviar_fotos y pregúntale cuál le gusta.").toString();
        }
        return sb.append("No se parece a ningún producto con foto de esa categoría (se compararon ").append(candidates.size())
                .append("). Si viste mal la categoría, vuelve a llamar con otra. Si no es un producto (boleta de pago, "
                        + "producto dañado, otra cosa), sigue las reglas de FOTOS DEL CLIENTE. Si sí es un producto, no "
                        + "digas que no lo tienen: ofrece lo más parecido con mostrar_catalogo.").toString();
    }

    /** La imagen 1 es la del cliente: la imagen n del catálogo es el candidato n - 2. */
    private static Map<String, Object> candidateAt(List<Map<String, Object>> candidates, int image) {
        int i = image - 2;
        return i >= 0 && i < candidates.size() ? candidates.get(i) : null;
    }

    private String candidateLine(Map<String, Object> r) {
        BigDecimal min = (BigDecimal) r.get("min_price");
        return "«" + titleCase(r.get("name")) + "» (" + captionPrice(r.get("min_id"), money(min)) + ")";
    }

    /** JSON que viene dentro de la respuesta de la IA (a veces entre ```), o null si no hay. */
    private JsonNode jsonIn(String text) {
        if (text == null) {
            return null;
        }
        int from = text.indexOf('{');
        int to = text.lastIndexOf('}');
        if (from < 0 || to <= from) {
            return null;
        }
        try {
            JsonNode n = objectMapper.readTree(text.substring(from, to + 1));
            return n.isObject() ? n : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private volatile String vocabulary;
    private volatile long vocabularyAt;
    private static final String FIXED_WORDS = "billetera, cincho, bolso, bolsa, mariconera, manos libres, llavero, "
            + "tarjetero, monedero, cuero, hebilla, reversible, casual, talla, café, negro, gena, coñac, tostado, whisky, "
            + "contra entrega, depósito, transferencia, VisaLink, Guatex, Forza, kiosco, garantía";

    /**
     * Palabras de la tienda para quien transcribe las notas de voz: categorías y nombres de los estilos que el bot
     * ofrece (Giorgio, Aldo, Adriano…). Se arma del catálogo y se guarda 10 minutos.
     */
    public String vocabulary() {
        String cached = vocabulary;
        if (cached != null && System.currentTimeMillis() - vocabularyAt < BRANDS_TTL_MS) {
            return cached;
        }
        Set<String> words = new LinkedHashSet<>();
        try {
            List<String> names = jdbc.queryForList("SELECT DISTINCT " + pname() + " FROM product p "
                    + "JOIN product_category c ON c.id = p.category_id WHERE " + active(), String.class);
            Set<String> seen = new LinkedHashSet<>();
            for (String name : names) {
                for (String w : (name == null ? "" : name).split("[^\\p{L}]+")) {
                    // Las palabras cortas (de, con, para) y los códigos no ayudan a quien transcribe.
                    if (w.length() >= 4 && seen.add(w.toLowerCase(Locale.ROOT)) && words.size() < 250) {
                        words.add(titleCase(w));
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("Chatbot: no se pudo armar el vocabulario del catálogo: {}", ex.getMessage());
        }
        String out = FIXED_WORDS + (words.isEmpty() ? "" : ", " + String.join(", ", words));
        vocabulary = out;
        vocabularyAt = System.currentTimeMillis();
        return out;
    }

    /** Categorías que el bot ofrece hoy, para el prompt: «cinchos, billeteras para caballero y dama, manos libres…». */
    String categoriesForPrompt() {
        try {
            List<String> names = jdbc.queryForList("SELECT c.name FROM product p JOIN product_category c ON c.id = p.category_id "
                    + "WHERE " + active() + " GROUP BY c.name ORDER BY COUNT(*) DESC", String.class);
            return String.join(", ", names.stream().map(n -> n.toLowerCase(Locale.ROOT)).toList());
        } catch (Exception ex) {
            return "";
        }
    }

    static final String STORE_URL = "https://fossilescorp.com";

    /**
     * Enlace de la tienda en línea para una categoría: /damas/bolsos, /caballeros/billeteras… Sale de lo publicado en la
     * página (product_web), buscando la palabra en la categoría del sistema o en la sección de la página. Si hay catálogo
     * de Meta configurado, arma además el catálogo nativo de WhatsApp de esa categoría: el enlace va en su texto.
     */
    String categoryLink(Session session, String category, String audience) {
        Set<String> words = nameWords(category);
        if (words.isEmpty()) {
            return "Dime la categoría (bolsos, billeteras, cinchos…) para darte el enlace.";
        }
        String department = storeDepartment(audience);
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder("w.published = TRUE AND w.department IS NOT NULL AND w.section IS NOT NULL AND ")
                .append(active());
        for (String w : words) {
            where.append(" AND (").append(String.format(NORM, "COALESCE(c.name, '')")).append(" LIKE ? OR ")
                    .append(String.format(NORM, "w.section")).append(" LIKE ?)");
            args.add("%" + w + "%");
            args.add("%" + w + "%");
        }
        if (department != null) {
            where.append(" AND LOWER(w.department) = ?");
            args.add(department);
        }
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList("SELECT LOWER(w.department) AS department, w.section, COUNT(*) AS n FROM product_web w "
                    + "JOIN product p ON p.id = w.product_id LEFT JOIN product_category c ON c.id = p.category_id WHERE " + where
                    + " GROUP BY LOWER(w.department), w.section ORDER BY COUNT(*) DESC", args.toArray());
        } catch (Exception ex) {
            log.warn("Bot: no se pudo armar el enlace de categoría: {}", ex.getMessage());
            rows = List.of();
        }
        // Una página por departamento: la sección con más productos de lo que pidió.
        Map<String, String> links = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String dept = String.valueOf(r.get("department"));
            String section = slug(String.valueOf(r.get("section")));
            if (!STORE_DEPARTMENTS.containsKey(dept) || section.isEmpty() || links.containsKey(dept)) {
                continue;
            }
            links.put(dept, titleCase(section.replace('-', ' ')) + " de " + STORE_DEPARTMENTS.get(dept) + ": " + STORE_URL + "/"
                    + dept + "/" + section);
        }
        if (links.isEmpty()) {
            return "Esa categoría no tiene página propia en la tienda en línea. Usa mostrar_catalogo con esa categoría y "
                    + "cantidad 3 para mandarle unas fotos.";
        }
        String nativeNote = nativeCatalogForLink(session, category, audience);
        if (nativeNote != null) {
            return "Página de la tienda con todos los estilos, fotos y precios:\n- " + String.join("\n- ", links.values())
                    + "\n" + nativeNote + " Tu texto va dentro del catálogo: una línea corta, luego "
                    + (links.size() == 1 ? "el enlace" : "los enlaces") + " copiado tal cual en una línea aparte («Y aquí "
                    + "puedes verlos todos:»), y al final pregúntale si busca algún estilo o color en especial. No escribas "
                    + "listado de productos ni precios.";
        }
        return "Página de la tienda con todos los estilos, fotos y precios:\n- " + String.join("\n- ", links.values())
                + "\nMándale " + (links.size() == 1 ? "el enlace" : "los enlaces (o pregúntale para quién es y manda solo ese)")
                + " en tu respuesta, copiado tal cual, en una línea aparte, y pregúntale si busca algún estilo o color en "
                + "especial. No escribas listado de productos ni precios. No se mandaron fotos.";
    }

    /**
     * Catálogo nativo de WhatsApp para acompañar el enlace de la categoría. null si no hay catálogo configurado, nada
     * sincronizado o la búsqueda falla: entonces sale solo el enlace. No pisa uno que ya armó mostrar_catalogo.
     */
    private String nativeCatalogForLink(Session session, String category, String audience) {
        if (session == null || settings.get(WaSettingsService.CATALOG_ID).isBlank()) {
            return null;
        }
        try {
            if (session.nativeCatalog == null) {
                List<Map<String, Object>> found = searchRows(null, category, audience, null, null, 60);
                session.nativeCatalog = nativeCatalog(titleCase(category), found);
            }
        } catch (Exception ex) {
            log.warn("Bot: no se pudo armar el catálogo de WhatsApp para el enlace: {}", ex.getMessage());
            return null;
        }
        if (session.nativeCatalog == null) {
            return null;
        }
        return "Además se enviará el catálogo de WhatsApp (tarjetas con foto y precio que el cliente toca) con "
                + session.nativeCatalog.items().size() + " estilos.";
    }

    private static final Map<String, String> STORE_DEPARTMENTS = Map.of("damas", "dama", "caballeros", "caballero", "ninos", "niño");

    private static String storeDepartment(String audience) {
        if (audience == null) {
            return null;
        }
        String a = WaChatbotService.plain(audience);
        if (a.startsWith("nin") || a.contains("kid") || a.contains("infantil")) {
            return "ninos";
        }
        if (a.startsWith("caballero") || a.startsWith("hombre")) {
            return "caballeros";
        }
        return a.startsWith("dama") || a.startsWith("mujer") ? "damas" : null;
    }

    /** Igual que slugify de la tienda: sin tildes, minúsculas y guiones. */
    private static String slug(String value) {
        return java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
    }

    private String categorySummary() {
        List<Map<String, Object>> cats = jdbc.queryForList("SELECT COALESCE(c.name, 'Otros') AS category, COUNT(DISTINCT " + pname() + ") AS n, "
                + "MIN(p.sale_price) AS min_price, MAX(p.sale_price) AS max_price FROM product p "
                + "LEFT JOIN product_category c ON c.id = p.category_id WHERE " + active()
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
                sb.append("\n- ").append(p.get("code")).append(": ").append(priceText(p))
                        .append(isUrl(p.get("image_url")) ? ", con foto" : ", sin foto");
            }
            return sb.toString();
        }
        Map<String, Object> p = products.get(0);
        long id = ((Number) p.get("id")).longValue();
        StringBuilder sb = new StringBuilder();
        sb.append(p.get("name")).append(" (código ").append(p.get("code")).append(", ").append(p.get("category"));
        String forWhom = audienceLabel(p);
        if (forWhom != null) {
            sb.append(", para ").append(forWhom);
        }
        if (p.get("cincho_type") != null) {
            sb.append(", cincho ").append(String.valueOf(p.get("cincho_type")).toLowerCase(Locale.ROOT));
        }
        sb.append(")\nPrecio: ").append(money((BigDecimal) p.get("sale_price")));
        if (p.get("discounted_price") instanceof BigDecimal d && d.signum() > 0 && d.compareTo((BigDecimal) p.get("sale_price")) < 0) {
            sb.append(" (con descuento: ").append(money(d)).append(")");
        }
        PromoPrice detailPromo = promoPrice(id);
        if (detailPromo != null) {
            sb.append("\nPrecio con la promoción en línea «").append(detailPromo.name()).append("»").append(detailPromo.paymentNote())
                    .append(": ").append(money(detailPromo.unit())).append(" por una pieza. Di este precio (y que el normal es ")
                    .append(money(detailPromo.regular())).append("); para varias piezas usa cotizar.");
        }
        sb.append("\nFoto: ").append(isUrl(p.get("image_url")) ? "sí (puedes enviarla con enviar_fotos)" : "no hay");
        List<String> colors = productionColors(p);
        if (!colors.isEmpty()) {
            sb.append("\nSe fabrica en estos colores: ").append(String.join(", ", colors)).append('.');
        }
        List<String> madeSizes = productionSizes(p);
        if (!madeSizes.isEmpty()) {
            sb.append("\nTallas que se fabrican: ").append(String.join(", ", madeSizes)).append('.');
        }
        sb.append("\n").append(measuresLine(p));

        // Nada de bodega ni existencias: todo se ofrece igual (lo que no hay se fabrica). El tiempo de entrega sale de
        // formas_pago_y_envio y solo se dice cuando va a comprar o pregunta cuándo le llega.
        sb.append("\nSe puede pedir en cualquiera de esos colores y tallas. No hables de bodega ni de existencias.");
        List<Map<String, Object>> kiosks = jdbc.queryForList("SELECT l.name AS kiosk, COALESCE(co.name, 'sin color') AS color, "
                + "SUM(ks.current_stock) AS qty FROM kiosco_stock ks JOIN locations l ON l.id = ks.location_id "
                + "LEFT JOIN colors co ON co.id = ks.color_id WHERE ks.product_id = ? AND ks.current_stock > 0 AND " + realKiosk()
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

    String queuePhotos(Session session, JsonNode requested, String color, String side) {
        List<String> wanted = new ArrayList<>();
        if (requested != null && requested.isArray()) {
            requested.forEach(c -> wanted.add(c.asText("").trim()));
        } else if (requested != null && requested.isTextual()) {
            wanted.add(requested.asText().trim());
        }
        List<String> queued = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        List<String> ambiguous = new ArrayList<>();
        boolean moreSides = false;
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
            if (side != null && !side.isBlank()) {
                String sides = queueSides(session, products, color, side);
                if (sides != null) {
                    queued.add(sides);
                } else {
                    missing.add(products.get(0).get("name") + " (no hay más fotos de otros lados)");
                }
                continue;
            }
            if (color != null && !color.isBlank()) {
                List<Long> ids = products.stream().map(p -> ((Number) p.get("id")).longValue()).toList();
                List<Map<String, Object>> ofColor = photosOfColor(productPhotos.photosOf(ids), color);
                String url = ofColor.isEmpty() ? null : String.valueOf(ofColor.get(0).get("image_url"));
                Map<String, Object> p0 = products.get(0);
                if (url != null && session.photos.size() < MAX_PHOTOS_PER_ANSWER
                        && session.photos.stream().noneMatch(ph -> ph.url().equals(url))) {
                    session.photos.add(new Photo(String.valueOf(p0.get("code")), url,
                            photoCaption(p0.get("name"), titleCase(color), captionPrice(p0.get("id"), money((BigDecimal) p0.get("sale_price"))))));
                    queued.add(p0.get("name") + " en " + color);
                    moreSides |= ofColor.size() > 1;
                    continue;
                }
                session.noPhotoColors.add(WaChatbotService.plain(color));
                missing.add(p0.get("name") + " en " + color + " (todavía NO hay foto de ese color: la que sale es de "
                        + "referencia, en OTRO color. Dile eso mismo; nunca escribas «mira el color " + color + " 👇»)");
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
                session.photos.add(new Photo(code, url, photoCaption(p.get("name"), null, captionPrice(p.get("id"), money((BigDecimal) p.get("sale_price"))))));
                queued.add(p.get("name") + " (" + code + ")");
            }
            if (session.photos.size() == before && urls.isEmpty()) {
                // Sin foto de referencia: usa la primera foto cargada en «fotos por color», si hay.
                List<Long> ids = products.stream().map(p -> ((Number) p.get("id")).longValue()).toList();
                Map<String, Object> any = productPhotos.photosOf(ids).stream().findFirst().orElse(null);
                Map<String, Object> p0 = products.get(0);
                if (any != null && session.photos.size() < MAX_PHOTOS_PER_ANSWER) {
                    String c = any.get("color_name") == null ? null : titleCase(any.get("color_name"));
                    session.photos.add(new Photo(String.valueOf(p0.get("code")), String.valueOf(any.get("image_url")),
                            photoCaption(p0.get("name"), c, captionPrice(p0.get("id"), money((BigDecimal) p0.get("sale_price"))))));
                    queued.add(p0.get("name") + (c == null ? "" : " " + c));
                } else {
                    missing.add(p0.get("name") + " (no tiene foto cargada)");
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!queued.isEmpty()) {
            sb.append("Se enviarán después de tu mensaje las fotos de: ").append(String.join(", ", queued)).append(".");
        }
        if (!missing.isEmpty()) {
            sb.append(sb.length() > 0 ? " " : "").append("Sin foto: ").append(String.join(", ", missing))
                    .append(".").append(NO_PHOTO_HINT);
        }
        if (moreSides) {
            sb.append(" Hay más fotos de otros lados: puedes ofrecerle verlo por dentro o por atrás (enviar_fotos con «lado»).");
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
        // Solo qué formas hay (de la más usada a la menos): sin conteos ni porcentajes, que son cifras del negocio.
        Set<String> payLabels = new LinkedHashSet<>();
        for (Map<String, Object> r : pays) {
            payLabels.add(paymentLabel(String.valueOf(r.get("method"))));
        }
        for (String label : payLabels) {
            sb.append("\n- ").append(label);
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
            // Los costos van del más común al menos común (la consulta ya los ordena), sin porcentajes.
            byCarrier.computeIfAbsent(c, x -> new ArrayList<>()).add(money((BigDecimal) r.get("cost")));
        }
        for (Map.Entry<String, List<String>> e : byCarrier.entrySet()) {
            List<String> costs = e.getValue();
            sb.append("\n- ").append(carrierLabel(e.getKey())).append(": ").append(costs.get(0))
                    .append(costs.size() > 1 ? " (el más común; también " + String.join(", ", costs.subList(1, costs.size())) + ")" : "");
        }
        sb.append("\nSi hay más de un costo y la INFORMACIÓN DE LA TIENDA no dice cuándo aplica cada uno, menciona el más "
                + "común y que el asesor lo confirma al cerrar.");

        sb.append("\n\nTiempo desde la compra hasta que se despacha (pedidos de los últimos 4 meses):");
        List<Map<String, Object>> times = jdbc.queryForList("SELECT COALESCE(in_production_order, false) AS produced, COUNT(*) AS n, "
                + "PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY " + DAYS_TO_DISPATCH + ") AS median, "
                + "PERCENTILE_CONT(0.8) WITHIN GROUP (ORDER BY " + DAYS_TO_DISPATCH + ") AS p80 "
                + "FROM online_sale WHERE dispatched_at IS NOT NULL AND sale_date >= ? AND CAST(dispatched_at AS timestamp) >= CAST(CAST(sale_date AS date) AS timestamp) "
                + "GROUP BY 1 ORDER BY 1", Timestamp.valueOf(LocalDateTime.now().minusMonths(4)));
        // Un solo rango (de lo más rápido a lo que tarda la mayoría): al cliente no se le explica si se fabrica o no.
        Double fastest = null;
        Double slowest = null;
        for (Map<String, Object> r : times) {
            if (r.get("median") instanceof Number m) {
                fastest = fastest == null ? m.doubleValue() : Math.min(fastest, m.doubleValue());
            }
            if (r.get("p80") instanceof Number p80) {
                slowest = slowest == null ? p80.doubleValue() : Math.max(slowest, p80.doubleValue());
            }
        }
        if (fastest != null && slowest != null) {
            sb.append("\n- Normalmente de ").append(days(fastest)).append(" a ").append(days(slowest))
                    .append(". Dilo así, sin explicar por qué varía.");
        }
        sb.append("\nA eso súmale el tránsito de la paquetería; si la INFORMACIÓN DE LA TIENDA no lo dice, no lo inventes. "
                + "Datos bancarios para depósito: solo los de la INFORMACIÓN DE LA TIENDA.");
        return sb.toString();
    }

    // ------------------------------------------------------------------ kioscos

    /** Palabras que la gente pone junto al lugar y no lo distinguen («centro comercial», «kiosco»…). */
    private static final Set<String> KIOSK_NOISE = Set.of("centro", "comercial", "kiosco", "kiosko", "quiosco", "tienda",
            "sucursal", "mall", "departamento", "municipio", "guatemala", "fossile", "fossiles");

    String kiosks(String place, String code) {
        return kiosks(place, code, false);
    }

    /**
     * El lugar tiene que coincidir COMPLETO («Puerto Barrios» no es «Barrio San Francisco» de Jalapa): primero contra
     * nombre, municipio, departamento y zona; solo si no sale nada, también contra la dirección. Si no hay kiosco en ese
     * lugar se dice así, y con producto se listan aparte los kioscos de OTROS lugares que lo tienen.
     */
    private String kiosks(String place, String code, boolean elsewhere) {
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder(realKiosk());
        Set<String> words = new LinkedHashSet<>(WaChatbotService.keywords(place));
        if (words.size() > 1) {
            Set<String> specific = new LinkedHashSet<>(words);
            specific.removeAll(KIOSK_NOISE);
            if (!specific.isEmpty()) {
                words = specific;
            }
        }
        if (place != null && words.isEmpty()) {
            words = new LinkedHashSet<>(List.of(WaChatbotService.plain(place.trim())));
        }
        if (!words.isEmpty()) {
            String base = "l.name, l.departamento, l.municipio, l.fel_municipio, l.fel_departamento, 'zona ' || l.zona";
            String placeFilter = null;
            for (String fields : List.of(base, base + ", l.fel_address_line")) {
                String haystack = String.format(NORM, "CONCAT_WS(' ', " + fields + ")");
                List<String> ands = new ArrayList<>();
                List<Object> likeArgs = new ArrayList<>();
                for (String w : words) {
                    ands.add(haystack + " LIKE ?");
                    likeArgs.add("%" + w + "%");
                }
                String candidate = "(" + String.join(" AND ", ands) + ")";
                Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM locations l WHERE " + realKiosk() + " AND " + candidate,
                        Integer.class, likeArgs.toArray());
                if (n != null && n > 0) {
                    placeFilter = candidate;
                    args.addAll(likeArgs);
                    break;
                }
            }
            if (placeFilter == null) {
                String none = "NO hay ningún kiosco de Fossiles en «" + place + "». Díselo claro al cliente; no digas que "
                        + "otro kiosco queda ahí ni le des la dirección de otro lugar como si fuera de ahí.";
                if (code != null) {
                    String others = kiosks(null, code, true);
                    return none + (others.startsWith("Ningún") || others.startsWith("No encontré")
                            ? " " + others
                            : "\nEn OTROS lugares (dile en cuál municipio y departamento queda cada uno) — " + others)
                            + "\nTambién se lo puedes enviar a domicilio a todo el país.";
                }
                return none + " Ofrécele envío a domicilio a todo el país o usa buscar_kioscos sin lugar para ver dónde sí hay.";
            }
            where.append(" AND ").append(placeFilter);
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
        if (!elsewhere) {
            sb.append("\nCada kiosco queda en el municipio y departamento que va entre paréntesis: dilo tal cual, nunca "
                    + "lo cambies por el lugar que mencionó el cliente.");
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
                        .append(String.valueOf(r.get("sale_date")).substring(0, 10)).append(": ").append(stripBrand(r.get("product_name")));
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
                sb.append("\n- ").append(String.valueOf(r.get("sale_date")).substring(0, 10)).append(": ").append(stripBrand(r.get("product_name")));
                if (r.get("color_name") != null) {
                    sb.append(" ").append(r.get("color_name"));
                }
                if (r.get("kiosk") != null) {
                    sb.append(" en ").append(kioskName(r.get("kiosk")));
                }
            }
        }
        if (session.contactId != null) {
            List<Map<String, Object>> warranties = jdbc.queryForList("SELECT invoice_label, ends_on, token FROM wa_warranty "
                    + "WHERE contact_id = ? AND status = 'ACTIVA' ORDER BY ends_on DESC LIMIT 5", session.contactId);
            if (!warranties.isEmpty()) {
                String base = settings.get(WaSettingsService.PUBLIC_BASE_URL).trim().replaceAll("/+$", "");
                sb.append("\nGarantías vigentes:");
                for (Map<String, Object> w : warranties) {
                    sb.append("\n- Factura ").append(w.get("invoice_label")).append(", vale hasta ").append(w.get("ends_on"));
                    if (!base.isEmpty() && w.get("token") != null) {
                        sb.append(". Su factura y garantía: ").append(base).append("/api/public/whatsapp/garantia/").append(w.get("token"));
                    }
                }
                sb.append("\nPara usarla, el cliente lleva el producto y su factura a cualquier kiosco.");
            }
        }
        List<Map<String, Object>> returns = jdbc.queryForList("SELECT s.sale_number, r.created_at, r.return_reason, "
                + "r.exchange_shipment_number FROM online_sale_return r JOIN online_sale s ON s.id = r.online_sale_id "
                + "WHERE REGEXP_REPLACE(COALESCE(s.phone, ''), '\\D', '', 'g') LIKE ? OR REGEXP_REPLACE(COALESCE(s.phone2, ''), '\\D', '', 'g') LIKE ? "
                + "ORDER BY r.created_at DESC LIMIT 5", last8, last8);
        if (!returns.isEmpty()) {
            sb.append("\nDevoluciones o cambios registrados:");
            for (Map<String, Object> r : returns) {
                sb.append("\n- Pedido ").append(r.get("sale_number")).append(", registrado el ")
                        .append(String.valueOf(r.get("created_at")).substring(0, 10));
                if (r.get("return_reason") != null) {
                    sb.append(" (").append(r.get("return_reason")).append(")");
                }
                if (r.get("exchange_shipment_number") != null) {
                    sb.append(", cambio enviado con ").append(r.get("exchange_shipment_number"));
                }
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ promociones, cotización, sugerencias, pedido

    String promotions() {
        StringBuilder sb = new StringBuilder();
        List<Map<String, Object>> promos = jdbc.queryForList("SELECT id, name, description, discount_type, discount_value, "
                + "start_date, end_date, audience_category, combo_buy_qty, combo_pay_qty, kiosk_location_id, kiosk_location_ids, "
                + "COALESCE(applies_kiosks, TRUE) AS for_kiosks, COALESCE(applies_online, FALSE) AS for_online "
                + "FROM kiosk_promotion WHERE active AND UPPER(COALESCE(status, 'APPROVED')) = 'APPROVED' "
                + "AND CURRENT_DATE BETWEEN CAST(start_date AS date) AND CAST(end_date AS date) ORDER BY end_date, id");
        List<Map<String, Object>> online = promos.stream().filter(p -> Boolean.TRUE.equals(p.get("for_online"))).toList();
        List<Map<String, Object>> kioskOnly = promos.stream()
                .filter(p -> !Boolean.TRUE.equals(p.get("for_online")) && Boolean.TRUE.equals(p.get("for_kiosks"))).toList();
        Long totalKiosks = promos.isEmpty() ? null
                : jdbc.queryForObject("SELECT COUNT(*) FROM locations l WHERE " + realKiosk(), Long.class);
        long kiosks = totalKiosks == null ? 0 : totalKiosks;
        if (online.isEmpty()) {
            sb.append("Promociones para compras en línea (este chat y la página): ninguna vigente hoy.");
        } else {
            sb.append("Promociones que SÍ aplican al comprar en línea (por este chat o en la página):");
            for (Map<String, Object> p : online) {
                sb.append("\n- ").append(promoLine(p, true));
                if (Boolean.TRUE.equals(p.get("for_kiosks"))) {
                    sb.append(" También aplica ").append(promoKiosks(p, kiosks)).append('.');
                }
            }
            sb.append("\nOfrécelas con seguridad: no hace falta que un asesor confirme. El descuento ya sale aplicado en "
                    + "cotizar y en registrar_pedido; usa cotizar para decir el precio final, no lo calcules tú.");
        }
        if (kioskOnly.isEmpty()) {
            sb.append("\nPromociones solo de kioscos: ninguna vigente hoy.");
        } else {
            sb.append("\nPromociones solo de kioscos (NO aplican en compras por este chat ni en la página):");
            for (Map<String, Object> p : kioskOnly) {
                sb.append("\n- ").append(promoLine(p, false)).append(" Aplica ").append(promoKiosks(p, kiosks)).append('.');
            }
            sb.append("\nSi pregunta por estas, dile claro que son únicamente comprando en el kiosco; no lo mandes con un "
                    + "asesor a confirmarlas.");
        }
        List<Map<String, Object>> discounted = jdbc.queryForList("SELECT " + pname() + " AS name, MIN(p.sale_price) AS price, "
                + "MIN(p.discounted_price) AS discounted FROM product p WHERE " + active() + " AND p.discounted_price > 0 "
                + "AND p.discounted_price < p.sale_price GROUP BY " + pname() + " ORDER BY MIN(p.discounted_price) LIMIT 15");
        if (discounted.isEmpty()) {
            sb.append("\nProductos con precio rebajado: ninguno.");
        } else {
            sb.append("\nProductos con precio rebajado:");
            for (Map<String, Object> d : discounted) {
                sb.append("\n- ").append(d.get("name")).append(": ").append(money((BigDecimal) d.get("discounted")))
                        .append(" (antes ").append(money((BigDecimal) d.get("price"))).append(")");
            }
        }
        return sb.toString();
    }

    /** «Nombre: descuento (hasta el …), para dama. Descripción.» */
    private String promoLine(Map<String, Object> p, boolean online) {
        StringBuilder sb = new StringBuilder().append(p.get("name")).append(": ").append(promoText(p, online))
                .append(" (hasta el ").append(String.valueOf(p.get("end_date")).substring(0, 10)).append(")");
        if (p.get("audience_category") != null) {
            sb.append(", para ").append(String.valueOf(p.get("audience_category")).toLowerCase(Locale.ROOT));
        }
        sb.append('.');
        if (p.get("description") != null && !String.valueOf(p.get("description")).isBlank()) {
            sb.append(' ').append(String.valueOf(p.get("description")).trim());
            if (sb.charAt(sb.length() - 1) != '.') {
                sb.append('.');
            }
        }
        return sb.toString();
    }

    /** Promoción de venta en línea ya calculada para un pedido: precio por unidad de cada línea, en el mismo orden. */
    record OnlinePromo(String name, BigDecimal discount, List<BigDecimal> unitPrices) {
    }

    /**
     * La promoción de venta en línea que cobraría la página por estas líneas, con el mismo motor y la misma regla: se
     * calcula sobre el precio normal y solo se usa si deja el total más bajo que los precios de hoy. null = ninguna.
     */
    OnlinePromo onlinePromo(List<BotOrderItem> items, String payment) {
        if (items == null || items.isEmpty()) {
            return null;
        }
        try {
            List<KioskPosService.OnlineLine> lines = new ArrayList<>();
            BigDecimal regularTotal = BigDecimal.ZERO;
            BigDecimal currentTotal = BigDecimal.ZERO;
            for (BotOrderItem it : items) {
                BigDecimal regular = com.fossiles.fossilescorebackend.application.util.OnlinePrice.up(jdbc.query("SELECT sale_price FROM product WHERE id = ?",
                        rs -> rs.next() ? rs.getBigDecimal(1) : null, it.productId()));
                if (regular == null || regular.signum() <= 0) {
                    regular = it.unitPrice();
                }
                BigDecimal qty = BigDecimal.valueOf(it.quantity());
                lines.add(new KioskPosService.OnlineLine(it.productId(), it.colorId(), it.size(), qty, regular));
                regularTotal = regularTotal.add(regular.multiply(qty));
                currentTotal = currentTotal.add(it.unitPrice().multiply(qty));
            }
            KioskPosService.OnlineDiscount promo = kioskPos.getObject().estimateOnlinePromotion(lines, null, payment);
            if (!promo.applies() || regularTotal.subtract(promo.discountAmount()).compareTo(currentTotal) >= 0) {
                return null;
            }
            List<BigDecimal> units = new ArrayList<>();
            BigDecimal newTotal = BigDecimal.ZERO;
            for (int i = 0; i < lines.size(); i++) {
                KioskPosService.OnlineLine line = lines.get(i);
                BigDecimal unit = line.unitPrice().multiply(line.quantity()).subtract(promo.lineDiscounts().get(i))
                        .max(BigDecimal.ZERO).divide(line.quantity(), 2, java.math.RoundingMode.HALF_UP);
                units.add(unit);
                newTotal = newTotal.add(unit.multiply(line.quantity()));
            }
            return new OnlinePromo(promo.promotionName(), regularTotal.subtract(newTotal).max(BigDecimal.ZERO), units);
        } catch (Exception ex) {
            log.warn("Bot: no se pudo calcular la promoción en línea: {}", ex.getMessage());
            return null;
        }
    }

    /** Formas de pago con las que se prueba la promoción cuando el cliente aún no elige: primero «cualquiera». */
    private static final String[] PROMO_PAYMENTS = {null, "TARJETA", "CONTRA_ENTREGA"};
    private static final long PROMO_CACHE_MS = 60_000;

    /** Precio de UNA pieza con la promoción de venta en línea. {@code payment} null = con cualquier forma de pago. */
    record PromoPrice(BigDecimal regular, BigDecimal unit, String name, String payment) {
        String paymentNote() {
            return WaBotTools.paymentNote(payment);
        }
    }

    private record CachedPromoPrice(PromoPrice price, long at) {
    }

    private final Map<Long, CachedPromoPrice> promoPrices = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile List<String> onlinePromoNames = List.of();
    private volatile long onlinePromoNamesAt;

    private static String paymentNote(String payment) {
        return payment == null ? "" : "TARJETA".equals(payment) ? " pagando con tarjeta" : " pagando contra entrega";
    }

    /** Promociones de venta en línea vigentes hoy (un minuto en memoria, para no consultarlas por cada producto). */
    private List<String> onlinePromoNames() {
        long now = System.currentTimeMillis();
        if (now - onlinePromoNamesAt > PROMO_CACHE_MS) {
            try {
                onlinePromoNames = kioskPos.getObject().getOnlinePromotions().stream().map(p -> p.getName()).toList();
            } catch (Exception ex) {
                log.warn("Bot: no se pudieron leer las promociones en línea: {}", ex.getMessage());
                onlinePromoNames = List.of();
            }
            onlinePromoNamesAt = now;
            promoPrices.clear();
        }
        return onlinePromoNames;
    }

    /**
     * Lo que cuesta hoy una pieza de este producto con la promoción de venta en línea, igual que en la página.
     * null = no hay promoción en línea o no mejora el precio de hoy.
     */
    PromoPrice promoPrice(Object productId) {
        if (!(productId instanceof Number number) || onlinePromoNames().isEmpty()) {
            return null;
        }
        long id = number.longValue();
        long now = System.currentTimeMillis();
        CachedPromoPrice hit = promoPrices.get(id);
        if (hit != null && now - hit.at() < PROMO_CACHE_MS) {
            return hit.price();
        }
        PromoPrice price = null;
        try {
            Map<String, Object> p = jdbc.queryForMap("SELECT sale_price, discounted_price FROM product WHERE id = ?", id);
            BigDecimal regular = com.fossiles.fossilescorebackend.application.util.OnlinePrice.up((BigDecimal) p.get("sale_price"));
            List<BotOrderItem> one = List.of(new BotOrderItem(id, null, null, null, null, null, 1, effectivePrice(p)));
            for (String payment : PROMO_PAYMENTS) {
                OnlinePromo promo = onlinePromo(one, payment);
                if (promo != null) {
                    price = new PromoPrice(regular, promo.unitPrices().get(0), promo.name(), payment);
                    break;
                }
            }
        } catch (Exception ex) {
            log.warn("Bot: no se pudo calcular el precio con promoción del producto {}: {}", id, ex.getMessage());
        }
        promoPrices.put(id, new CachedPromoPrice(price, now));
        return price;
    }

    /** Precio para el modelo: el normal y, si hay promoción en línea, el que queda con ella. */
    private String priceText(Map<String, Object> p) {
        String regular = money((BigDecimal) p.get("sale_price"));
        PromoPrice promo = promoPrice(p.get("id"));
        return promo == null ? regular : regular + " normal, " + money(promo.unit()) + " con la promoción en línea «"
                + promo.name() + "»" + promo.paymentNote();
    }

    /** Precio que lee el cliente en la foto: con promoción en línea, «Q 298.00 (antes Q 350.00)». */
    private String captionPrice(Object productId, String fallback) {
        PromoPrice promo = promoPrice(productId);
        return promo == null ? fallback : money(promo.unit()) + promo.paymentNote() + " (antes " + money(promo.regular()) + ")";
    }

    /** Aviso para las listas que solo traen el precio normal. */
    private String promoHint() {
        List<String> names = onlinePromoNames();
        return names.isEmpty() ? "" : "\n(Son precios normales. Hoy hay promoción en línea «" + String.join("», «", names)
                + "»: antes de decir un precio usa ver_producto o cotizar, que ya lo traen con la promoción.)";
    }

    private String promoText(Map<String, Object> p, boolean online) {
        String type = String.valueOf(p.get("discount_type")).toUpperCase(Locale.ROOT);
        BigDecimal value = p.get("discount_value") instanceof BigDecimal b ? b : BigDecimal.ZERO;
        if (p.get("combo_buy_qty") instanceof Number buy && p.get("combo_pay_qty") instanceof Number pay && buy.intValue() > 0) {
            return "lleva " + buy.intValue() + " y paga " + pay.intValue();
        }
        return switch (type) {
            case "PERCENT" -> value.stripTrailingZeros().toPlainString() + " % de descuento";
            case "AMOUNT", "FIXED" -> money(value) + " de descuento";
            case "TIERED_PERCENT" -> {
                List<String> tiers = new ArrayList<>();
                for (Map<String, Object> t : jdbc.queryForList("SELECT t.audience_category, t.discount_value, c.name AS category "
                        + "FROM kiosk_promotion_tier t LEFT JOIN product_category c ON c.id = t.category_id "
                        + "WHERE t.promotion_id = ? ORDER BY t.discount_value DESC", ((Number) p.get("id")).longValue())) {
                    String target = t.get("category") != null ? String.valueOf(t.get("category"))
                            : t.get("audience_category") != null ? String.valueOf(t.get("audience_category")) : "todo";
                    tiers.add(((BigDecimal) t.get("discount_value")).stripTrailingZeros().toPlainString() + " % en "
                            + target.toLowerCase(Locale.ROOT));
                }
                yield tiers.isEmpty() ? "descuento por categoría" : String.join(", ", tiers);
            }
            default -> online ? "promoción especial (el precio con la promoción sale en cotizar)"
                    : "promoción especial (el detalle lo confirman en el kiosco)";
        };
    }

    private String promoKiosks(Map<String, Object> p, long totalKiosks) {
        Set<Long> ids = new LinkedHashSet<>();
        if (p.get("kiosk_location_ids") != null) {
            for (String part : String.valueOf(p.get("kiosk_location_ids")).split(",")) {
                if (part.trim().matches("\\d+")) {
                    ids.add(Long.parseLong(part.trim()));
                }
            }
        }
        if (ids.isEmpty() && p.get("kiosk_location_id") instanceof Number n) {
            ids.add(n.longValue());
        }
        if (ids.isEmpty() || ids.size() >= totalKiosks) {
            return "en todos los kioscos";
        }
        List<String> names = jdbc.queryForList("SELECT l.name FROM locations l WHERE l.id = ANY(?) AND " + realKiosk()
                + " ORDER BY l.name", String.class, (Object) ids.toArray(Long[]::new));
        if (names.size() > 8) {
            return "en " + names.size() + " kioscos";
        }
        return "en " + String.join(", ", names.stream().map(WaBotTools::kioskName).toList());
    }

    /** Más de esto ya es compra por mayor: precio y tiempo los da un asesor. */
    static final int BIG_ORDER_UNITS = 20;

    String quote(Session session, JsonNode items) {
        List<String[]> wanted = new ArrayList<>();
        if (items != null && items.isArray()) {
            for (JsonNode it : items) {
                if (it.isTextual()) {
                    wanted.add(new String[]{it.asText(), "1"});
                } else {
                    wanted.add(new String[]{firstText(it, "producto", "nombre", "codigo"), it.path("cantidad").asText("1")});
                }
            }
        } else if (items != null && items.isTextual()) {
            wanted.add(new String[]{items.asText(), "1"});
        }
        if (wanted.isEmpty()) {
            return "Indica qué productos quiere cotizar.";
        }
        long units = 0;
        for (String[] w : wanted) {
            try {
                units += Math.max(1, (long) Double.parseDouble(w[1]));
            } catch (NumberFormatException ex) {
                units += 1;
            }
        }
        if (units > BIG_ORDER_UNITS) {
            return "Pedido grande (" + units + " unidades): NO des total ni tiempo. Dile en una frase que para cantidades "
                    + "así un asesor le arma el precio por mayor y el tiempo de entrega, y usa pasar_a_asesor.";
        }
        StringBuilder sb = new StringBuilder("Cotización:");
        BigDecimal subtotal = BigDecimal.ZERO;
        boolean approx = false;
        List<BotOrderItem> quoted = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        for (String[] w : wanted) {
            if (w[0] == null || w[0].isBlank()) {
                continue;
            }
            int qty;
            try {
                qty = Math.max(1, (int) Double.parseDouble(w[1]));
            } catch (NumberFormatException ex) {
                qty = 1;
            }
            List<Map<String, Object>> products = findProducts(w[0]);
            if (products.isEmpty()) {
                problems.add("«" + w[0] + "» no está en el catálogo");
                continue;
            }
            String many = ambiguity(w[0], products);
            if (many != null) {
                problems.add(many);
                continue;
            }
            BigDecimal min = null;
            BigDecimal max = null;
            for (Map<String, Object> p : products) {
                BigDecimal price = effectivePrice(p);
                min = min == null || price.compareTo(min) < 0 ? price : min;
                max = max == null || price.compareTo(max) > 0 ? price : max;
            }
            BigDecimal line = min.multiply(BigDecimal.valueOf(qty));
            subtotal = subtotal.add(line);
            for (Map<String, Object> p : products) {
                if (effectivePrice(p).compareTo(min) == 0) {
                    quoted.add(new BotOrderItem(((Number) p.get("id")).longValue(), String.valueOf(p.get("code")),
                            String.valueOf(p.get("name")), null, null, null, qty, min));
                    break;
                }
            }
            sb.append("\n- ").append(qty).append(" × ").append(products.get(0).get("name")).append(": ")
                    .append(min.compareTo(max) == 0 ? money(min) : "desde " + money(min) + " (hasta " + money(max) + " según modelo)")
                    .append(" = ").append(money(line));
            approx |= min.compareTo(max) != 0;
        }
        if (subtotal.signum() == 0) {
            return String.join("\n", problems);
        }
        BigDecimal shipping = jdbc.query("SELECT shipping_cost FROM online_sale WHERE shipping_cost > 0 AND sale_date >= ? "
                        + "GROUP BY shipping_cost ORDER BY COUNT(*) DESC LIMIT 1",
                rs -> rs.next() ? rs.getBigDecimal(1) : null, Timestamp.valueOf(LocalDateTime.now().minusMonths(3)));
        sb.append("\nSubtotal: ").append(money(subtotal));
        // Sin forma de pago elegida: si la promoción la pide, se cotiza con la que sí aplica y se dice cuál es.
        OnlinePromo promo = null;
        String promoPayment = null;
        for (String pay : PROMO_PAYMENTS) {
            promo = onlinePromo(quoted, pay);
            if (promo != null) {
                promoPayment = pay;
                break;
            }
        }
        if (promo != null) {
            BigDecimal withPromo = BigDecimal.ZERO;
            for (int i = 0; i < quoted.size(); i++) {
                withPromo = withPromo.add(promo.unitPrices().get(i).multiply(BigDecimal.valueOf(quoted.get(i).quantity())));
            }
            sb.append("\nPromoción en línea «").append(promo.name()).append("»: −").append(money(subtotal.subtract(withPromo)))
                    .append("\nSubtotal con la promoción: ").append(money(withPromo))
                    .append(promoPayment == null ? " (ya aplica comprando por este chat; según la forma de pago puede variar)"
                            : " (aplica comprando por este chat" + paymentNote(promoPayment) + "; con otra forma de pago no aplica, díselo)");
            subtotal = withPromo;
        }
        Map<String, Object> open = openOnlineOrder(session == null ? null : session.phone);
        if (open != null) {
            sb.append("\nEnvío: Q 0.00. El cliente tiene el pedido n.º ").append(open.get("sale_number"))
                    .append(" que todavía no se despacha: esto va en ESE MISMO ENVÍO y NO se cobra otro. Díselo así.")
                    .append("\nTotal de lo que agrega: ").append(money(subtotal));
        } else if (shipping != null) {
            sb.append("\nEnvío más común: ").append(money(shipping)).append("\nTotal aproximado: ")
                    .append(money(subtotal.add(shipping)));
        }
        sb.append(approx ? "\n(El precio exacto depende del modelo/color que elija.)" : "")
                .append(open != null ? "\nEl asesor confirma el total final al cerrar."
                        : "\nEl asesor confirma el total final y el costo de envío al cerrar.");
        for (String p : problems) {
            sb.append("\n").append(p);
        }
        return sb.toString();
    }

    String recommend(String q) {
        if (q == null) {
            return "Indica el producto de referencia.";
        }
        List<Map<String, Object>> products = findProducts(q);
        if (products.isEmpty()) {
            return "No encontré «" + q + "». Usa buscar_productos o mas_vendidos.";
        }
        String many = ambiguity(q, products);
        if (many != null) {
            return many;
        }
        Map<String, Object> base = products.get(0);
        long baseId = ((Number) base.get("id")).longValue();
        Long categoryId = jdbc.query("SELECT category_id FROM product WHERE id = ?", rs -> rs.next() ? (Long) rs.getObject(1, Long.class) : null, baseId);
        BigDecimal price = effectivePrice(base);
        String audience = base.get("audience_category") == null ? null : String.valueOf(base.get("audience_category"));
        String inStock = "(EXISTS (SELECT 1 FROM product_inventory_location x JOIN locations l ON l.id = x.location_id "
                + "WHERE x.product_id = p.id AND l.code = 'BODEGA_PT' AND x.quantity > 0) OR EXISTS (SELECT 1 FROM kiosco_stock ks "
                + "JOIN locations l ON l.id = ks.location_id WHERE ks.product_id = p.id AND ks.current_stock > 0 AND " + realKiosk() + "))";
        String eff = "COALESCE(NULLIF(p.discounted_price, 0), p.sale_price)";
        String audienceFilter = (audience == null ? "" : " AND UPPER(COALESCE(p.audience_category, 'UNISEX')) IN (UPPER(?), 'UNISEX')")
                + " AND COALESCE(p.cincho_for_kids, false) = " + Boolean.TRUE.equals(base.get("cincho_for_kids"));
        StringBuilder sb = new StringBuilder("Referencia: ").append(base.get("name")).append(" (").append(money(price)).append(")")
                .append(promoHint());

        List<Object> args = new ArrayList<>(List.of(categoryId == null ? -1L : categoryId, base.get("name")));
        if (audience != null) {
            args.add(audience);
        }
        args.add(price.multiply(new BigDecimal("0.65")));
        args.add(price.multiply(new BigDecimal("1.35")));
        args.add(price);
        List<Map<String, Object>> similar = jdbc.queryForList("SELECT " + pname() + " AS name, MIN(" + eff + ") AS min_price, MAX(" + eff + ") AS max_price, "
                + "BOOL_OR(p.image_url LIKE 'http%') AS photo FROM product p WHERE " + active() + " AND p.category_id = ? AND " + pname() + " <> ?"
                + audienceFilter + " AND " + eff + " BETWEEN ? AND ? AND " + inStock
                + " GROUP BY " + pname() + " ORDER BY ABS(MIN(" + eff + ") - ?), " + pname() + " LIMIT 5", args.toArray());
        appendSuggestions(sb, "Parecidos", similar);

        List<Object> cheapArgs = new ArrayList<>(List.of(categoryId == null ? -1L : categoryId, base.get("name")));
        if (audience != null) {
            cheapArgs.add(audience);
        }
        cheapArgs.add(price.multiply(new BigDecimal("0.9")));
        List<Map<String, Object>> cheaper = jdbc.queryForList("SELECT " + pname() + " AS name, MIN(" + eff + ") AS min_price, MAX(" + eff + ") AS max_price, "
                + "BOOL_OR(p.image_url LIKE 'http%') AS photo FROM product p WHERE " + active() + " AND p.category_id = ? AND " + pname() + " <> ?"
                + audienceFilter + " AND " + eff + " < ? AND p.sale_price > 10 AND " + inStock
                + " GROUP BY " + pname() + " ORDER BY MIN(" + eff + ") DESC LIMIT 3", cheapArgs.toArray());
        appendSuggestions(sb, "Más económicos", cheaper);

        List<Map<String, Object>> rules = jdbc.queryForList("SELECT DISTINCT " + pname() + " AS name, " + eff + " AS min_price, " + eff + " AS max_price, "
                + "p.image_url LIKE 'http%' AS photo, r.offer_text, p.audience_category AS target_audience, "
                + "COALESCE(p.cincho_for_kids, false) AS target_kids, to_jsonb(r) ->> 'source_audience' AS source_audience "
                + "FROM wa_cross_sell_rule r JOIN product p ON (p.id = r.target_product_id OR (r.target_product_id IS NULL "
                + "AND p.category_id = (to_jsonb(r) ->> 'target_category_id')::bigint)) "
                + "WHERE r.active AND " + active() + " AND p.id <> ? AND (r.source_product_id = ? OR r.source_category_id = ?) "
                + "ORDER BY 1 LIMIT 300",
                baseId, baseId, categoryId == null ? -1L : categoryId);
        // Igual que la oferta por WhatsApp: no se cruza el público (dama/caballero/niño) del producto de referencia.
        String baseAudience = WaAudience.of(audience, Boolean.TRUE.equals(base.get("cincho_for_kids")));
        rules = rules.stream().filter(r -> {
            String target = WaAudience.of((String) r.get("target_audience"), Boolean.TRUE.equals(r.get("target_kids")));
            String ruleAudience = (String) r.get("source_audience");
            return WaAudience.compatible(baseAudience, target) && WaAudience.compatible(ruleAudience, baseAudience)
                    && WaAudience.compatible(ruleAudience, target);
        }).limit(4).toList();
        if (rules.isEmpty()) {
            rules = bestSellerRows(null, audience, categoryId, 3);
        }
        appendSuggestions(sb, "Combina con", rules);
        return sb.toString();
    }

    private void appendSuggestions(StringBuilder sb, String title, List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return;
        }
        sb.append("\n").append(title).append(":");
        for (Map<String, Object> r : rows) {
            BigDecimal min = (BigDecimal) r.get("min_price");
            BigDecimal max = (BigDecimal) r.get("max_price");
            sb.append("\n- ").append(r.get("name")).append(": ")
                    .append(max == null || min.compareTo(max) == 0 ? money(min) : money(min) + " a " + money(max))
                    .append(Boolean.TRUE.equals(r.get("photo")) ? " (con foto)" : "");
            if (r.get("offer_text") != null && !String.valueOf(r.get("offer_text")).isBlank()) {
                sb.append(" — ").append(r.get("offer_text"));
            }
        }
    }

    String bestSellers(String category, String audience) {
        Long categoryId = null;
        if (category != null) {
            categoryId = jdbc.query("SELECT id FROM product_category c WHERE " + String.format(NORM, "c.name") + " LIKE ? LIMIT 1",
                    rs -> rs.next() ? rs.getLong(1) : null, "%" + WaChatbotService.plain(singular(category)) + "%");
            if (categoryId == null) {
                return "No hay una categoría «" + category + "». " + categorySummary();
            }
        }
        List<Map<String, Object>> rows = bestSellerRows(categoryId, audience, null, 8);
        if (rows.isEmpty()) {
            return "No hay ventas recientes con ese filtro.";
        }
        StringBuilder sb = new StringBuilder("Lo más vendido (últimos 90 días, de más a menos; no des cifras):");
        for (Map<String, Object> r : rows) {
            BigDecimal min = (BigDecimal) r.get("min_price");
            BigDecimal max = (BigDecimal) r.get("max_price");
            sb.append("\n- ").append(r.get("name")).append(" (").append(r.get("category")).append("): ")
                    .append(min.compareTo(max) == 0 ? money(min) : money(min) + " a " + money(max))
                    .append(Boolean.TRUE.equals(r.get("photo")) ? ", con foto" : "");
        }
        return sb.append(promoHint()).toString();
    }

    /** Más vendidos por unidades (kioscos + en línea, 90 días). Sin empaques (precio de Q10 o menos). */
    private List<Map<String, Object>> bestSellerRows(Long categoryId, String audience, Long excludeCategoryId, int limit) {
        Timestamp since = Timestamp.valueOf(LocalDateTime.now().minusDays(90));
        List<Object> args = new ArrayList<>(List.of(since, since));
        StringBuilder where = new StringBuilder(active()).append(" AND p.sale_price > 10");
        if (categoryId != null) {
            where.append(" AND p.category_id = ?");
            args.add(categoryId);
        }
        if (excludeCategoryId != null) {
            where.append(" AND COALESCE(p.category_id, -1) <> ?");
            args.add(excludeCategoryId);
        }
        appendAudience(where, args, audience);
        String eff = "COALESCE(NULLIF(p.discounted_price, 0), p.sale_price)";
        return jdbc.queryForList("WITH sold AS (SELECT i.product_id, SUM(i.quantity) AS q FROM kiosk_sale_item i "
                + "JOIN kiosk_sale s ON s.id = i.kiosk_sale_id WHERE s.sale_date >= ? AND COALESCE(s.status, '') <> 'VOID' "
                + "GROUP BY i.product_id UNION ALL SELECT product_id, SUM(quantity) FROM online_sale WHERE sale_date >= ? "
                + "AND COALESCE(status, '') NOT IN ('ANULADA', 'DEVOLUCION') GROUP BY product_id) "
                + "SELECT " + pname() + " AS name, COALESCE(c.name, 'sin categoría') AS category, MIN(" + eff + ") AS min_price, MAX(" + eff + ") AS max_price, "
                + "BOOL_OR(p.image_url LIKE 'http%') AS photo FROM sold JOIN product p ON p.id = sold.product_id "
                + "LEFT JOIN product_category c ON c.id = p.category_id WHERE " + where
                + " GROUP BY " + pname() + ", COALESCE(c.name, 'sin categoría') ORDER BY SUM(sold.q) DESC LIMIT " + limit, args.toArray());
    }

    String registerOrder(Session session, JsonNode args) {
        // Pedido anterior sin despachar: lo nuevo va en ese mismo envío (sin cobrar otro) y con sus mismos datos.
        Map<String, Object> open = args.path("envio_aparte").asBoolean(false) ? null : openOnlineOrder(session.phone);
        if (open != null) {
            args = withOpenOrderData(args, open);
        }
        String payment = paymentOf(text(args, "forma_pago"));
        List<String> problems = new ArrayList<>();
        List<BotOrderItem> items = resolveOrderItems(args.path("productos"), problems);
        if (items == null) {
            return "Pedido grande: NO lo registres. Dile en una frase que para cantidades así un asesor le arma el precio "
                    + "por mayor y usa pasar_a_asesor.";
        }
        // Misma promoción de venta en línea que cobra la página: el precio que dice el bot es el que queda en la venta.
        OnlinePromo promo = payment == null ? null : onlinePromo(items, payment);
        if (promo != null) {
            List<BotOrderItem> priced = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                BotOrderItem it = items.get(i);
                priced.add(new BotOrderItem(it.productId(), it.code(), it.name(), it.colorId(), it.colorName(), it.size(),
                        it.quantity(), promo.unitPrices().get(i)));
            }
            items = priced;
        }
        Map<String, String> fields = new LinkedHashMap<>();
        // «[Dirección exacta]», «(municipio y departamento)»: el formulario copiado tal cual no es un dato del cliente.
        args = withoutPlaceholders(args, "nombre", "direccion", "departamento", "indicaciones", "correo", "notas");
        fields.put("Nombre", text(args, "nombre"));
        fields.put("Productos", items.isEmpty() ? null : orderLines(items));
        fields.put("Promoción", promo == null ? null : promo.name() + " (−" + money(promo.discount()) + ", ya aplicada en los precios)");
        fields.put("Dirección", text(args, "direccion"));
        fields.put("Municipio y departamento", text(args, "departamento"));
        fields.put("Indicaciones de entrega", text(args, "indicaciones"));
        // La gente escribe «este», «el mismo» o pega otra cosa: si no es un celular válido, va el número de este WhatsApp.
        String phone1 = orderPhone(text(args, "telefono"), text(args, "nit"));
        if (phone1 == null && session.phone != null) {
            phone1 = WaOrderService.localPhone(session.phone);
        }
        String phone2 = orderPhone(text(args, "telefono2"), text(args, "nit"));
        if (phone2 != null && phone2.equals(phone1)) {
            phone2 = null;
        }
        fields.put("Celular 1", phone1);
        fields.put("Celular 2", phone2);
        fields.put("NIT", text(args, "nit"));
        fields.put("Correo", text(args, "correo"));
        fields.put("Forma de pago", payment == null ? null : PAYMENT_LABEL.get(payment));
        fields.put("Empaque de regalo", text(args, "empaque_regalo"));
        fields.put("Notas", text(args, "notas"));
        List<String> missing = new ArrayList<>();
        for (String required : List.of("Nombre", "Productos", "Dirección", "Forma de pago")) {
            if (fields.get(required) == null) {
                missing.add(required.toLowerCase(Locale.ROOT));
            }
        }
        if (fields.get("Celular 1") == null) {
            // Messenger / Instagram: no hay número del chat al cual caer; sin celular no se puede entregar.
            missing.add("celular");
        }
        if (!problems.isEmpty()) {
            return "No se pudo registrar todavía: " + String.join("; ", problems) + ". Pregúntale al cliente en una línea "
                    + "y vuelve a usar registrar_pedido con todo.";
        }
        if (!missing.isEmpty()) {
            return "Faltan datos para registrar el pedido: " + String.join(", ", missing) + ". Pídeselos al cliente. "
                    + "El pedido NO quedó registrado: no le digas que sí. Solo valen los datos que el cliente escribió en "
                    + "este chat; no pongas el texto del formulario ni datos inventados.";
        }
        // NIT: si no es CF se consulta en la SAT (por el certificador FEL) y el cliente confirma el nombre antes de registrar.
        NitCheck nit = checkNit(text(args, "nit"));
        if (nit.problem() != null) {
            return nit.problem();
        }
        boolean saidYes = session.nitQuestionAnswered != null && nit.nit() != null
                && session.nitQuestionAnswered.replaceAll("[^0-9Kk]", "").toUpperCase(Locale.ROOT)
                .contains(nit.nit().replaceAll("[^0-9Kk]", "").toUpperCase(Locale.ROOT));
        if ("VERIFICADO".equals(nit.status()) && !saidYes && !args.path("nit_confirmado").asBoolean(false)) {
            return "El NIT " + nit.nit() + " está a nombre de " + nit.name() + ". Antes de registrar, pregúntale al cliente "
                    + "en una línea si la factura va a ese nombre. Si dice que sí, vuelve a usar registrar_pedido con los "
                    + "mismos datos y nit_confirmado=true. Si dice que no, pídele el NIT correcto o que sea CF.";
        }
        fields.put("NIT", "CF".equals(nit.status()) ? "CF" : nit.nit()
                + ("VERIFICADO".equals(nit.status()) ? " (" + nit.name() + ", verificado en SAT)" : " (sin verificar en SAT)"));
        BigDecimal net = BigDecimal.ZERO;
        for (BotOrderItem it : items) {
            net = net.add(it.unitPrice().multiply(BigDecimal.valueOf(it.quantity())));
        }
        BigDecimal shipping = open != null ? BigDecimal.ZERO
                : "CONTRA_ENTREGA".equals(payment) ? new BigDecimal("30.00") : new BigDecimal("15.00");
        String shipNote = open != null ? "sin otro envío: va junto con su pedido n.º " + open.get("sale_number")
                + ", que todavía no se despacha; díselo" : "envío incluido";
        String gift = text(args, "empaque_regalo");
        session.orderDraft = new BotOrder(payment, text(args, "nombre"), text(args, "direccion"), text(args, "departamento"),
                text(args, "indicaciones"), phone1, phone2, nit.nit(),
                text(args, "correo"), gift != null && WaChatbotService.plain(gift).startsWith("s"), text(args, "notas"),
                items, net, shipping, nit.name(), nit.status(), promo == null ? null : promo.name(),
                promo == null ? null : promo.discount());
        fields.put("Total", open != null
                ? money(net) + " (sin otro envío: va junto con la venta n.º " + open.get("sale_number") + ")"
                : money(net.add(shipping)) + " (productos " + money(net) + " + envío " + money(shipping) + ")");
        boolean live = settings.botOrdersLive(session.contactId);
        boolean confirmedNow = "CONTRA_ENTREGA".equals(payment) && live;
        StringBuilder summary = new StringBuilder(confirmedNow
                ? "Venta contra entrega creada por el asistente:" : "Pedido por confirmar (lo tomó el asistente):");
        fields.forEach((k, v) -> {
            if (v != null) {
                summary.append("\n").append(k).append(": ").append(v);
            }
        });
        if (session.phone != null) {
            summary.append("\nWhatsApp: ").append(WaPhone.pretty(session.phone));
        }
        session.order = summary.toString();
        String total = money(net.add(shipping));
        Object sentTopicId = null;
        StringBuilder out;
        if (confirmedNow) {
            // Contra entrega: tampoco se confirma solo; un asesor lo revisa en Ventas en línea o en el chat.
            out = new StringBuilder("Pedido REGISTRADO contra entrega, TODAVÍA NO CONFIRMADO. Total " + total + " ("
                    + shipNote + "), se paga en efectivo al recibir. Dile en una o dos líneas que ya quedó registrado con lo "
                    + "que pidió y que un asesor lo revisa y le confirma por este chat. NO digas «confirmado». No lo pases "
                    + "a asesor.");
        } else {
            session.handoff = true;
            session.handoffReason = "Pedido por confirmar pago";
            // Depósito o transferencia: las cuentas (texto y foto del tema de la tienda) salen solas, sin esperar al asesor.
            Map<String, Object> accounts = "DEPOSITO".equals(payment) ? accountsTopic() : null;
            if (accounts != null) {
                sentTopicId = accounts.get("id");
                if (accounts.get("body") != null && !String.valueOf(accounts.get("body")).isBlank()) {
                    session.followUps.add(String.valueOf(accounts.get("body")).trim());
                }
                queueTopicImages(session, accounts);
            }
            String how = switch (payment) {
                case "DEPOSITO" -> accounts != null
                        ? "valida el pago; las cuentas para el depósito o transferencia YA se le mandan solas en el mensaje "
                        + "que sigue (texto y foto): dile que ahí abajo van, NO las copies ni digas que un asesor se las manda. El asesor lo confirma"
                        : "le manda los datos para el depósito o transferencia";
                case "VISALINK" -> "le manda el enlace de VisaLink para pagar con tarjeta";
                default -> "lo confirma";
            };
            String proof = "VISALINK".equals(payment) ? "el comprobante del pago" : "el número de boleta o de transferencia";
            out = new StringBuilder("Pedido REGISTRADO por " + total + " (" + shipNote + "), TODAVÍA NO CONFIRMADO. Un asesor "
                    + how + " por este chat. Cuando pague, que mande aquí " + proof + ": el asesor lo valida y hasta "
                    + "entonces el pedido queda confirmado. Díselo al cliente en una o dos líneas y agradécele. NO digas "
                    + "«confirmado» ni «pago recibido».");
        }
        if (promo != null) {
            out.append(" El total ya lleva la promoción «").append(promo.name()).append("» (−")
                    .append(money(promo.discount())).append("); menciónasela.");
        }
        for (Map<String, Object> topic : infoTopics.activeTopics()) {
            if (Boolean.TRUE.equals(topic.get("send_on_order")) && !java.util.Objects.equals(topic.get("id"), sentTopicId)) {
                int queued = queueTopicImages(session, topic);
                out.append("\nSe le manda también «").append(topic.get("title")).append("»");
                if (queued > 0) {
                    out.append(" (").append(queued).append(queued == 1 ? " foto" : " fotos").append(", van solas)");
                }
                if (topic.get("body") != null) {
                    out.append(": ").append(topic.get("body"));
                }
            }
        }
        return out.toString();
    }

    /** status: CF, VERIFICADO o SIN_VERIFICAR. problem: lo que el bot le tiene que decir al cliente (NIT malo). */
    record NitCheck(String nit, String name, String status, String problem) {
    }

    /** Lo que significa «consumidor final»: vacío, CF, C/F, C-F, c.f., consumidor final. */
    static boolean isFinalConsumer(String raw) {
        if (raw == null) {
            return true;
        }
        String k = WaChatbotService.plain(raw).replaceAll("[^a-z0-9]", "");
        return k.isEmpty() || k.equals("cf") || k.equals("consumidorfinal") || k.equals("nit") || k.equals("no")
                || k.equals("sinnit");
    }

    /** Dígito verificador del NIT de Guatemala (módulo 11, K = 10). Igual que en el POS de kioscos. */
    static boolean validNitDigit(String nit) {
        if (nit == null || nit.length() < 2) {
            return false;
        }
        String body = nit.substring(0, nit.length() - 1);
        char verifier = nit.charAt(nit.length() - 1);
        if (!body.chars().allMatch(Character::isDigit)) {
            return false;
        }
        int factor = body.length() + 1;
        int total = 0;
        for (char c : body.toCharArray()) {
            total += Character.getNumericValue(c) * factor;
            factor--;
        }
        int modulus = (11 - (total % 11)) % 11;
        char expected = modulus == 10 ? 'K' : Character.forDigit(modulus, 10);
        return Character.toUpperCase(verifier) == expected;
    }

    NitCheck checkNit(String raw) {
        if (isFinalConsumer(raw)) {
            return new NitCheck("CF", null, "CF", null);
        }
        String nit = raw.toUpperCase(Locale.ROOT).replaceAll("[^0-9K]", "");
        if (!validNitDigit(nit)) {
            return new NitCheck(nit, null, null, "El NIT «" + raw.trim() + "» no es válido (puede tener un número de más o "
                    + "de menos). Pídele al cliente que lo revise en una línea, o si prefiere, la factura va a CF. No lo registres "
                    + "todavía.");
        }
        try {
            TaxpayerLookupResponse found = felReceptor.lookup(nit);
            String name = found.getCustomerName();
            if (name == null || name.isBlank()) {
                return new NitCheck(nit, null, "SIN_VERIFICAR", null);
            }
            return new NitCheck(found.getTaxId() == null ? nit : found.getTaxId(), name.trim(), "VERIFICADO", null);
        } catch (BusinessException ex) {
            String msg = ex.getMessage() == null ? "" : ex.getMessage();
            String m = WaChatbotService.plain(msg);
            // El servicio no está configurado o no respondió: no se detiene la venta, el asesor revisa el NIT.
            if (m.startsWith("no se pudo") || m.contains("no esta habilitada") || m.contains("credenciales")
                    || m.contains("respuesta vacia") || m.contains("formato de respuesta") || m.contains("datos completos")) {
                log.warn("Bot: no se pudo verificar el NIT {}: {}", nit, msg);
                return new NitCheck(nit, null, "SIN_VERIFICAR", null);
            }
            return new NitCheck(nit, null, null, "La SAT no reconoce el NIT " + nit + " (" + msg + "). Pídele al cliente que "
                    + "lo revise en una línea, o si prefiere, la factura va a CF. No lo registres todavía.");
        }
    }

    /**
     * Celular de Guatemala de 8 dígitos (empieza con 2 a 7), sin el 502. null si no lo es: «este», «el mismo», un NIT
     * pegado en el campo equivocado, un número incompleto…
     */
    static String orderPhone(String raw, String nit) {
        if (raw == null) {
            return null;
        }
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.length() == 11 && digits.startsWith("502")) {
            digits = digits.substring(3);
        }
        if (digits.length() != 8 || digits.charAt(0) < '2' || digits.charAt(0) > '7') {
            return null;
        }
        String nitDigits = nit == null ? "" : nit.replaceAll("[^0-9]", "");
        return digits.equals(nitDigits) ? null : digits;
    }

    static final Map<String, String> PAYMENT_LABEL = Map.of(
            "CONTRA_ENTREGA", "Contra entrega (efectivo)",
            "DEPOSITO", "Depósito o transferencia",
            "VISALINK", "Tarjeta por VisaLink");

    /** CONTRA_ENTREGA, DEPOSITO, VISALINK o null si no se entiende. */
    /** Días hacia atrás en que un pedido sin despachar todavía cuenta para mandar algo más en el mismo envío. */
    private static final int OPEN_ORDER_DAYS = 30;

    /**
     * El pedido en línea más reciente de este número que todavía no sale (sin despachar ni anular). Mientras exista, lo
     * que el cliente agregue va en ese mismo envío y no se le cobra otro. null si no tiene o ya se despachó.
     */
    Map<String, Object> openOnlineOrder(String phone) {
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        if (digits.length() < 8) {
            return null;
        }
        String last8 = "%" + digits.substring(digits.length() - 8);
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT sale_number, customer_name, address, invoice_tax_id, "
                    + "email, payment_method, phone2 FROM online_sale WHERE dispatched_at IS NULL "
                    + "AND status IN ('PENDIENTE', 'EN_PRODUCCION', 'PRODUCIDO') AND sale_date >= ? "
                    + "AND (REGEXP_REPLACE(COALESCE(phone, ''), '\\D', '', 'g') LIKE ? "
                    + "OR REGEXP_REPLACE(COALESCE(phone2, ''), '\\D', '', 'g') LIKE ?) ORDER BY sale_date DESC, id DESC LIMIT 1",
                    Timestamp.valueOf(LocalDateTime.now().minusDays(OPEN_ORDER_DAYS)), last8, last8);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception ex) {
            log.warn("No se pudo buscar el pedido sin despachar de {}: {}", last8, ex.getMessage());
            return null;
        }
    }

    /** Para el prompt: si el cliente tiene un pedido sin despachar, lo que agregue no paga otro envío. null si no tiene. */
    public String openOrderContext(String phone) {
        Map<String, Object> open = openOnlineOrder(phone);
        if (open == null) {
            return null;
        }
        return "Tiene la venta en línea n.º " + open.get("sale_number") + " que TODAVÍA NO SE DESPACHA. Si quiere agregar "
                + "otro producto, va en ese mismo envío y NO se le cobra otro envío: no le mandes el formulario ni le pidas "
                + "otra vez nombre, dirección, NIT o forma de pago (son los de ese pedido); confirma producto y color y usa "
                + "registrar_pedido solo con lo nuevo. Solo si pide que vaya a otra dirección se cobra envío aparte "
                + "(envio_aparte=true y sus datos).";
    }

    /** Completa lo que el cliente no repitió con los datos del pedido que todavía no se despacha y deja la nota para bodega. */
    private JsonNode withOpenOrderData(JsonNode args, Map<String, Object> open) {
        com.fasterxml.jackson.databind.node.ObjectNode a = args != null && args.isObject()
                ? ((com.fasterxml.jackson.databind.node.ObjectNode) args).deepCopy() : objectMapper.createObjectNode();
        String pay = String.valueOf(open.get("payment_method"));
        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("nombre", open.get("customer_name"));
        defaults.put("direccion", open.get("address"));
        defaults.put("nit", open.get("invoice_tax_id"));
        defaults.put("correo", open.get("email"));
        defaults.put("telefono2", open.get("phone2"));
        defaults.put("forma_pago", pay.startsWith("CONTRA") ? "CONTRA_ENTREGA" : pay.startsWith("VISA") || pay.startsWith("TARJETA") ? "VISALINK" : "DEPOSITO");
        defaults.forEach((k, v) -> {
            if (text(a, k) == null && v != null && !String.valueOf(v).isBlank()) {
                a.put(k, String.valueOf(v));
            }
        });
        String note = "MISMO ENVÍO que la venta n.º " + open.get("sale_number") + " (sin despachar): mandar junto, no se cobra otro envío";
        a.put("notas", text(a, "notas") == null ? note : note + ". " + text(a, "notas"));
        return a;
    }

    static String paymentOf(String raw) {
        if (raw == null) {
            return null;
        }
        String p = WaChatbotService.plain(raw);
        if (p.contains("contra") || p.contains("efectivo")) {
            return "CONTRA_ENTREGA";
        }
        if (p.contains("visa") || p.contains("tarjeta") || p.contains("link")) {
            return "VISALINK";
        }
        if (p.contains("deposit") || p.contains("transfer")) {
            return "DEPOSITO";
        }
        return null;
    }

    private static String orderLines(List<BotOrderItem> items) {
        List<String> lines = new ArrayList<>();
        for (BotOrderItem it : items) {
            StringBuilder s = new StringBuilder().append(it.quantity()).append(" × ").append(it.name());
            if (it.colorName() != null) {
                s.append(" ").append(it.colorName());
            }
            if (it.size() != null) {
                s.append(" talla ").append(it.size());
            }
            s.append(" (").append(it.code()).append(") a ").append(money(it.unitPrice()));
            lines.add(s.toString());
        }
        return String.join("; ", lines);
    }

    /**
     * Busca cada producto del pedido con su color y talla en el sistema. Lo que no cuadra va a problems para que el bot
     * se lo pregunte al cliente. null = pedido grande (va a asesor).
     */
    private List<BotOrderItem> resolveOrderItems(JsonNode list, List<String> problems) {
        List<BotOrderItem> items = new ArrayList<>();
        if (list == null || !list.isArray() || list.isEmpty()) {
            if (list != null && list.isTextual() && !list.asText().isBlank()) {
                problems.add("manda los productos como lista, cada uno con producto, color, talla (cinchos) y cantidad");
            }
            return items;
        }
        long units = 0;
        for (JsonNode it : list) {
            units += Math.max(1, it.path("cantidad").asInt(1));
        }
        if (units > BIG_ORDER_UNITS) {
            return null;
        }
        Map<String, Long> colorIds = new LinkedHashMap<>();
        jdbc.query("SELECT id, name FROM colors", rs -> {
            colorIds.putIfAbsent(WaChatbotService.plain(rs.getString("name")).trim(), rs.getLong("id"));
        });
        for (JsonNode it : list) {
            String asked = it.isTextual() ? it.asText() : firstText(it, "producto", "codigo", "nombre");
            if (isBlank(asked)) {
                continue;
            }
            List<Map<String, Object>> found = findProducts(asked);
            if (found.isEmpty()) {
                problems.add("«" + asked + "» no está en el catálogo");
                continue;
            }
            String many = ambiguity(asked, found);
            if (many != null) {
                problems.add(many);
                continue;
            }
            Map<String, Object> p = found.get(0);
            String name = String.valueOf(p.get("name"));
            String color = it.isTextual() ? null : text(it, "color");
            String colorName = null;
            Long colorId = null;
            List<String> colors = productionColors(p);
            if (!colors.isEmpty()) {
                if (isBlank(color)) {
                    problems.add("falta el color de " + name + " (hay: " + String.join(", ", colors) + ")");
                    continue;
                }
                String wanted = WaChatbotService.plain(color).trim();
                colorName = colors.stream().filter(c -> WaChatbotService.plain(c).equals(wanted)).findFirst()
                        .orElse(colors.stream().filter(c -> WaChatbotService.plain(c).contains(wanted)).findFirst().orElse(null));
                if (colorName == null) {
                    problems.add(name + " no se hace en " + color + " (hay: " + String.join(", ", colors) + ")");
                    continue;
                }
                colorId = colorIds.get(WaChatbotService.plain(colorName).trim());
            } else if (!isBlank(color)) {
                colorName = titleCase(color);
                colorId = colorIds.get(WaChatbotService.plain(color).trim());
            }
            String size = it.isTextual() ? null : text(it, "talla");
            List<String> sizes = productionSizes(p);
            if (!sizes.isEmpty()) {
                if (isBlank(size)) {
                    problems.add("falta la talla de " + name + " (de " + sizes.get(0) + " a " + sizes.get(sizes.size() - 1) + ")");
                    continue;
                }
                String clean = size.replaceAll("[^0-9]", "");
                if (!sizes.contains(clean)) {
                    problems.add(name + " no viene en talla " + size + " (de " + sizes.get(0) + " a " + sizes.get(sizes.size() - 1) + ")");
                    continue;
                }
                size = clean;
            } else {
                size = null;
            }
            int qty = it.isTextual() ? 1 : Math.max(1, it.path("cantidad").asInt(1));
            items.add(new BotOrderItem(((Number) p.get("id")).longValue(), String.valueOf(p.get("code")), name, colorId,
                    colorName, size, qty, effectivePrice(p)));
        }
        return items;
    }

    /** info_tienda: el texto del tema para la IA y sus fotos en cola. */
    String storeTopic(Session session, String query) {
        List<Map<String, Object>> topics = infoTopics.activeTopics();
        if (topics.isEmpty()) {
            return "No hay temas de la tienda cargados.";
        }
        Map<String, Object> best = null;
        int bestScore = 0;
        String q = WaChatbotService.plain(query == null ? "" : query);
        for (Map<String, Object> t : topics) {
            String title = WaChatbotService.plain(String.valueOf(t.get("title")));
            String hay = title + " " + WaChatbotService.plain(String.valueOf(t.get("when_to_use")));
            int score = title.equals(q) ? 100 : 0;
            for (String w : nameWords(q)) {
                if (hay.contains(w)) {
                    score++;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                best = t;
            }
        }
        if (best == null) {
            StringBuilder sb = new StringBuilder("No encontré ese tema. Los temas son:");
            topics.forEach(t -> sb.append("\n- ").append(t.get("title")));
            return sb.toString();
        }
        StringBuilder sb = new StringBuilder("Tema: ").append(best.get("title"));
        if (best.get("body") != null) {
            sb.append("\n").append(best.get("body"));
        }
        if (WaChatbotService.plain(best.get("title") + " " + best.get("when_to_use")).contains("talla")) {
            sb.append("\n(Esta guía es SOLO para tallas de cinchos. Si el cliente pregunta las medidas o el tamaño de un "
                    + "bolso, billetera, mochila u otro producto, NO le mandes esto: usa ver_producto con ese producto.)");
        }
        int queued = queueTopicImages(session, best);
        if (queued > 0) {
            sb.append("\n(Se le mandan ").append(queued).append(queued == 1 ? " foto" : " fotos")
                    .append(" de este tema después de tu respuesta; no las describas.)");
        }
        return sb.toString();
    }

    /** El tema de la tienda con las cuentas bancarias (título con «cuenta»); null si no hay uno activo. */
    private Map<String, Object> accountsTopic() {
        for (Map<String, Object> topic : infoTopics.activeTopics()) {
            if (WaChatbotService.plain(String.valueOf(topic.get("title"))).contains("cuenta")) {
                return topic;
            }
        }
        return null;
    }

    private int queueTopicImages(Session session, Map<String, Object> topic) {
        int queued = 0;
        List<String> images = WaInfoTopicService.images(topic.get("images"));
        for (int i = 0; i < images.size(); i++) {
            if (session.photos.size() >= MAX_PHOTOS_PER_ANSWER) {
                break;
            }
            String url = images.get(i);
            if (session.photos.stream().anyMatch(p -> p.url().equals(url))) {
                continue;
            }
            String caption = String.valueOf(topic.get("title")) + (images.size() > 1 ? " (" + (i + 1) + "/" + images.size() + ")" : "");
            session.photos.add(new Photo("INFO-" + topic.get("id"), url, caption));
            queued++;
        }
        return queued;
    }

    private static BigDecimal effectivePrice(Map<String, Object> p) {
        // Venta en línea cobra en quetzales enteros, hacia arriba.
        BigDecimal sale = (BigDecimal) p.get("sale_price");
        if (p.get("discounted_price") instanceof BigDecimal d && d.signum() > 0 && d.compareTo(sale) < 0) {
            return com.fossiles.fossilescorebackend.application.util.OnlinePrice.up(d);
        }
        return com.fossiles.fossilescorebackend.application.util.OnlinePrice.up(sale);
    }

    // ------------------------------------------------------------------ utilidades

    /**
     * Productos por código, nombre exacto o, si no, por las palabras del nombre como las escribe el cliente
     * («billetera giorgio», «el bob negro»): se quedan los que más palabras comparten con el nombre.
     */
    private List<Map<String, Object>> findProducts(String codeOrName) {
        String q = codeOrName.trim();
        String select = "SELECT p.id, p.code, " + pname() + " AS name, p.sale_price, p.discounted_price, p.image_url, p.audience_category, "
                + "p.cincho_type, p.cincho_for_kids, COALESCE(c.name, 'sin categoría') AS category FROM product p "
                + "LEFT JOIN product_category c ON c.id = p.category_id WHERE " + active();
        List<Map<String, Object>> byCode = jdbc.queryForList(select + " AND UPPER(p.code) = UPPER(?)", q);
        if (!byCode.isEmpty()) {
            return byCode;
        }
        List<Map<String, Object>> byName = jdbc.queryForList(select + " AND " + String.format(NORM, pname()) + " = ? ORDER BY p.code",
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
            score.append(" + CASE WHEN ").append(String.format(NORM, pname())).append(" LIKE ? THEN 2 ")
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
                    .append(priceText(first)).append(")");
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
            out.add(stem(raw));
            if (out.size() >= 6) {
                break;
            }
        }
        return out;
    }

    /** Quita el plural: «casuales» → «casual», «colores» → «color», «reversibles» → «reversible», «bolsas» → «bolsa». */
    static String stem(String word) {
        if (word.length() <= 4 || !word.endsWith("s")) {
            return word;
        }
        int n = word.length();
        if (word.endsWith("es") && n >= 6 && !isVowel(word.charAt(n - 3)) && isVowel(word.charAt(n - 4))) {
            return word.substring(0, n - 2);
        }
        return word.substring(0, n - 1);
    }

    private static boolean isVowel(char c) {
        return "aeiou".indexOf(c) >= 0;
    }

    private void appendAudience(StringBuilder where, List<Object> args, String audience) {
        if (audience == null) {
            return;
        }
        String a = WaChatbotService.plain(audience);
        if (a.startsWith("nina")) {
            where.append(" AND COALESCE(p.cincho_for_kids, false) AND UPPER(COALESCE(p.audience_category, '')) <> 'CABALLERO'");
        } else if (a.equals("nino") || a.startsWith("nino ")) {
            where.append(" AND COALESCE(p.cincho_for_kids, false) AND UPPER(COALESCE(p.audience_category, '')) <> 'DAMA'");
        } else if (a.startsWith("nin") || a.contains("kid") || a.contains("infantil")) {
            where.append(" AND COALESCE(p.cincho_for_kids, false)");
        } else if (a.startsWith("caballero") || a.startsWith("hombre")) {
            where.append(" AND UPPER(COALESCE(p.audience_category, '')) IN ('CABALLERO', 'UNISEX') AND NOT COALESCE(p.cincho_for_kids, false)");
        } else if (a.startsWith("dama") || a.startsWith("mujer")) {
            where.append(" AND UPPER(COALESCE(p.audience_category, '')) IN ('DAMA', 'UNISEX') AND NOT COALESCE(p.cincho_for_kids, false)");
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

    /** Igual que AUDIENCE_LABEL, en Java. */
    static String audienceLabel(Map<String, Object> p) {
        String a = p.get("audience_category") == null ? "" : String.valueOf(p.get("audience_category")).toUpperCase(Locale.ROOT);
        if (Boolean.TRUE.equals(p.get("cincho_for_kids"))) {
            return "DAMA".equals(a) ? "niña" : "CABALLERO".equals(a) ? "niño" : "niño o niña";
        }
        return a.isEmpty() ? null : a.toLowerCase(Locale.ROOT);
    }

    private static boolean isCincho(Map<String, Object> p) {
        return String.valueOf(p.get("category")).toUpperCase(Locale.ROOT).startsWith("CINCHO")
                || p.get("cincho_type") != null || Boolean.TRUE.equals(p.get("cincho_for_kids"));
    }

    /** Colores en que se fabrica: los de la regla de colores que le aplique; si ninguna, su receta de cuero por color. */
    private List<String> productionColors(Map<String, Object> p) {
        long productId = ((Number) p.get("id")).longValue();
        // Reglas «Colores que se fabrican» (Configuración > Reglas del bot); si ninguna aplica, la receta de cuero.
        List<String> byRule = jdbc.queryForList("SELECT " + rules().colorDisplay() + " FROM product p WHERE p.id = ?",
                String.class, productId);
        if (!byRule.isEmpty() && byRule.get(0) != null && !byRule.get(0).isBlank()) {
            return List.of(byRule.get(0).split("\\|"));
        }
        return jdbc.queryForList("SELECT DISTINCT co.name FROM product_variant_leather v JOIN colors co ON co.id = v.color_id "
                        + "WHERE v.product_id = ? ORDER BY co.name", String.class, ((Number) p.get("id")).longValue())
                .stream().map(WaBotTools::titleCase).toList();
    }

    private static final java.util.regex.Pattern HAS_CM = java.util.regex.Pattern.compile("\\d\\s*cm", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * Medidas del producto para ver_producto. Salen de la ficha de la página (product_web.measures o, si está vacío, las
     * frases de la descripción que traen centímetros). Un cincho se mide por talla; los demás, si no tienen el dato, lo
     * dicen claro para que el bot no conteste con la guía de tallas de cinchos.
     */
    private String measuresLine(Map<String, Object> p) {
        String found = null;
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT measures, description FROM product_web WHERE product_id = ?", ((Number) p.get("id")).longValue());
            if (!rows.isEmpty()) {
                found = measuresFrom((String) rows.get(0).get("measures"), (String) rows.get(0).get("description"));
            }
        } catch (Exception ex) {
            log.warn("Bot: no se pudieron leer las medidas del producto {}: {}", p.get("code"), ex.getMessage());
        }
        if (found != null) {
            return "Medidas de este producto: " + found + " Dilas tal cual si pregunta cuánto mide o de qué tamaño es.";
        }
        if (isCincho(p)) {
            return "Medidas: es un cincho, su largo depende de la talla (para elegir talla: info_tienda «Guía de tallas»).";
        }
        return "Medidas de este producto: no están cargadas. Si pregunta cuánto mide, dile que de ese modelo no tienes la "
                + "medida exacta y ofrécele que un asesor se la confirme (pasar_a_asesor si acepta). NO uses la guía de "
                + "tallas: es solo de cinchos.";
    }

    /** El campo de medidas si viene lleno; si no, las frases de la descripción que hablan de centímetros. */
    static String measuresFrom(String measures, String description) {
        if (measures != null && !measures.isBlank()) {
            return endWithDot(measures.replaceAll("\\s+", " ").trim());
        }
        if (description == null || description.isBlank()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        // Corta por renglón y por punto seguido de espacio («29.5cm» no se parte).
        for (String piece : description.split("\\R|(?<=\\.)\\s+")) {
            String s = piece.replaceAll("\\s+", " ").trim();
            if (HAS_CM.matcher(s).find()) {
                parts.add(endWithDot(s.replaceFirst("(?i)^medidas?\\s*[:,]?\\s*", "")));
            }
        }
        return parts.isEmpty() ? null : String.join(" ", parts);
    }

    private static String endWithDot(String s) {
        return s.endsWith(".") ? s : s + ".";
    }

    /** Tallas que se fabrican: solo cinchos (niño 16–30, adulto 30–46). */
    private static List<String> productionSizes(Map<String, Object> p) {
        if (!isCincho(p)) {
            return List.of();
        }
        return Boolean.TRUE.equals(p.get("cincho_for_kids"))
                ? KioscoInventoryInitRules.KIDS_CINCHO_SIZES
                : KioscoInventoryInitRules.ADULT_CINCHO_SIZES;
    }

    /** «CINCHO DE NIÑO REVERSIBLE» → «Cincho de niño reversible» para lo que ve el cliente. */
    static String titleCase(Object name) {
        if (name == null) {
            return "";
        }
        String lower = name.toString().trim().toLowerCase(Locale.ROOT);
        return lower.isEmpty() ? lower : Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
    }


    private static String money(BigDecimal value) {
        return WaKioskRemarketingService.money(value);
    }

    /** Nombre del producto sin marcas de terceros, como expresión SQL sobre {@code p.name}. */
    private String pname() {
        return "TRIM(REGEXP_REPLACE(REGEXP_REPLACE(p.name, '" + brandRegex() + "', ' ', 'gi'), '\\s{2,}', ' ', 'g'))";
    }

    /** Lo mismo en Java, para nombres que llegan guardados en las ventas o en textos libres. */
    String stripBrand(Object name) {
        if (name == null) {
            return "";
        }
        String out = name.toString();
        for (String b : brands()) {
            out = out.replaceAll("(?i)\\b" + WaBotRuleService.regexWord(b) + "\\b", " ");
        }
        return out.replaceAll("\\s{2,}", " ").trim();
    }

    // ------------------------------------------------------------------ reglas del bot (tabla wa_bot_rule)

    /** Reglas que crea Marketing en Configuración > Reglas del bot, ya convertidas a SQL ({@link WaBotRuleService}). */
    WaBotRuleService.Compiled rules() {
        return botRules.compiled();
    }

    /** Qué puede ofrecer el bot: activo, con precio y sin lo que excluyen las reglas «No ofrecer» y «Marca». */
    private String active() {
        return rules().active();
    }

    /** Kioscos de verdad: fuera las ubicaciones de las reglas «Ubicación que no cuenta». */
    private String realKiosk() {
        return rules().realKiosk();
    }

    /** Colores en que se fabrica como texto normalizado («negro cafe gena»): por regla o por receta. */
    private String colorText() {
        return rules().colorText();
    }

    private String brandRegex() {
        brands();
        return brandRegex;
    }

    private List<String> brands() {
        long now = System.currentTimeMillis();
        WaBotRuleService.Compiled current = rules();
        if (brands != null && now - brandsLoadedAt < BRANDS_TTL_MS && brandsLoadedAt >= current.builtAt()) {
            return brands;
        }
        // Lo que se quita del nombre: reglas «Marca» y «Quitar palabra», más las marcas del stock de Entrecueros.
        Set<String> all = new LinkedHashSet<>(current.stripWords());
        try {
            for (String raw : jdbc.queryForList("SELECT DISTINCT UPPER(TRIM(hardware_condition)) FROM kiosco_stock "
                    + "WHERE hardware_condition IS NOT NULL AND TRIM(hardware_condition) <> ''", String.class)) {
                for (String part : raw.split(":")) {
                    String b = part.trim();
                    // Solo letras, números y espacios: va dentro de un literal SQL y de una expresión regular.
                    if (b.length() >= 3 && b.matches("[A-Z0-9 ]+") && !current.notBrands().contains(b)) {
                        all.add(b);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("No se pudieron leer las marcas del stock: {}", e.getMessage());
        }
        // Las más largas primero, para que «TOMMY HILFIGER» se quite entera antes que «TOMMY».
        List<String> sorted = new ArrayList<>(all);
        sorted.sort((a, b) -> b.length() - a.length());
        brandRegex = "\\y(" + String.join("|", sorted.stream().map(WaBotRuleService::regexWord).toList()) + ")\\y";
        brands = sorted;
        brandsLoadedAt = now;
        return sorted;
    }

    private static boolean isUrl(Object value) {
        return value != null && value.toString().startsWith("http");
    }

    private static String singular(String word) {
        String w = word.trim();
        return w.length() > 4 && (w.endsWith("s") || w.endsWith("S")) ? w.substring(0, w.length() - 1) : w;
    }

    /** Etiquetas del formulario de pedido: si un dato es solo esto, el cliente no lo dio. */
    private static final java.util.regex.Pattern FORM_LABEL = java.util.regex.Pattern.compile(
            "^(?:nombre(?: completo)?|direccion(?: exacta| completa)?|municipio(?: y departamento)?|departamento|"
                    + "indicaciones(?: de entrega)?|referencias?|correo(?: electronico)?|celular(?: 1| 2)?|telefonos?|"
                    + "por confirmar|pendiente|no (?:indicado|proporcionado|especificado)|sin (?:dato|datos|especificar)|"
                    + "n/?a|x+|-+|\\?+)$");

    /** ¿Es texto de relleno? Corchetes o llaves de plantilla, o la pura etiqueta del formulario. */
    static boolean placeholder(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim();
        if (v.matches(".*[\\[\\]{}<>].*")) {
            return true;
        }
        String plain = WaChatbotService.plain(v).replaceAll("[():*_.]", " ").replaceAll("\\s+", " ").trim();
        return plain.isEmpty() || FORM_LABEL.matcher(plain).matches();
    }

    /** Copia de los argumentos sin los campos que traen texto de relleno. */
    private static JsonNode withoutPlaceholders(JsonNode args, String... fields) {
        if (args == null || !args.isObject()) {
            return args;
        }
        com.fasterxml.jackson.databind.node.ObjectNode copy = ((com.fasterxml.jackson.databind.node.ObjectNode) args).deepCopy();
        for (String f : fields) {
            if (placeholder(text(copy, f))) {
                copy.remove(f);
            }
        }
        return copy;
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
