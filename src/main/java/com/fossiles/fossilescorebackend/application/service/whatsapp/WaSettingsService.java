package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Configuración de WhatsApp (Meta Cloud API), remarketing de kioscos y chatbot de IA.
 * Tabla clave/valor {@code wa_setting} (scripts/produccion-whatsapp-chatbot/01-antes-del-back-tablas-y-permisos.sql). Si la tabla no existe,
 * todo el módulo queda apagado sin romper el resto del sistema.
 * Los secretos (tokens, llaves) nunca salen completos hacia el front: se devuelven enmascarados.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaSettingsService {

    static final String TABLE = "wa_setting";

    // --- Envío -----------------------------------------------------------------------------------------------
    /** OFF (no envía nada, la cola espera), TEST (solo números de prueba), LIVE (envía a clientes reales). */
    public static final String SEND_MODE = "WA_SEND_MODE";
    public static final String TEST_PHONES = "WA_TEST_PHONES";
    // --- Meta Cloud API ----------------------------------------------------------------------------------------
    public static final String GRAPH_VERSION = "WA_GRAPH_VERSION";
    public static final String ACCESS_TOKEN = "WA_ACCESS_TOKEN";
    public static final String APP_SECRET = "WA_APP_SECRET";
    public static final String VERIFY_TOKEN = "WA_VERIFY_TOKEN";
    public static final String BUSINESS_ACCOUNT_ID = "WA_BUSINESS_ACCOUNT_ID";
    public static final String KIOSK_PHONE_NUMBER_ID = "WA_KIOSK_PHONE_NUMBER_ID";
    public static final String KIOSK_DISPLAY_PHONE = "WA_KIOSK_DISPLAY_PHONE";
    public static final String ONLINE_PHONE_NUMBER_ID = "WA_ONLINE_PHONE_NUMBER_ID";
    public static final String ONLINE_DISPLAY_PHONE = "WA_ONLINE_DISPLAY_PHONE";
    public static final String PUBLIC_BASE_URL = "WA_PUBLIC_BASE_URL";
    /** Catálogo de Meta (Commerce Manager) conectado al número: el sistema le sincroniza los productos. */
    public static final String CATALOG_ID = "WA_CATALOG_ID";
    /** Enlace de cada producto en el catálogo (Meta lo exige); vacío = wa.me del número de venta en línea. */
    public static final String CATALOG_LINK = "WA_CATALOG_LINK";
    /** Estado interno de la sincronización (no se edita en pantalla). */
    public static final String INTERNAL_PREFIX = "WA_INTERNAL_";
    public static final String CATALOG_SYNCED_IDS = INTERNAL_PREFIX + "CATALOG_SYNCED_IDS";
    public static final String CATALOG_SYNC_STATE = INTERNAL_PREFIX + "CATALOG_SYNC_STATE";
    // --- Kioscos: factura + garantía ----------------------------------------------------------------------------
    public static final String INVOICE_ENABLED = "INVOICE_ENABLED";
    public static final String INVOICE_TEMPLATE = "INVOICE_TEMPLATE";
    public static final String INVOICE_TEMPLATE_LANG = "INVOICE_TEMPLATE_LANG";
    public static final String WARRANTY_MONTHS = "WARRANTY_MONTHS";
    /** Horario en que atienden las encargadas de los kioscos (texto; el chatbot atiende siempre). */
    public static final String KIOSK_HOURS = "KIOSK_HOURS";
    // --- Kioscos: remarketing (venta cruzada) -------------------------------------------------------------------
    public static final String CROSS_SELL_ENABLED = "CROSS_SELL_ENABLED";
    public static final String CROSS_SELL_DELAY_DAYS = "CROSS_SELL_DELAY_DAYS";
    public static final String CROSS_SELL_SEND_HOUR = "CROSS_SELL_SEND_HOUR";
    /** Kioscos donde funciona el módulo (ids de locations separados por coma). Vacío = todos. */
    public static final String KIOSK_PILOT_IDS = "KIOSK_PILOT_IDS";
    public static final String CROSS_SELL_TEMPLATE = "CROSS_SELL_TEMPLATE";
    public static final String CROSS_SELL_TEMPLATE_LANG = "CROSS_SELL_TEMPLATE_LANG";
    // --- Chatbot IA ---------------------------------------------------------------------------------------------
    public static final String AI_ENABLED = "AI_ENABLED";
    /**
     * true = el bot solo contesta a los números de prueba aunque el envío esté en LIVE (para probarlo con el número
     * real sin que le conteste a los clientes); sus pedidos quedan como borrador de prueba.
     */
    public static final String AI_TEST_ONLY = "AI_TEST_ONLY";
    /** true = las notas de voz del cliente se transcriben y el bot las contesta como si las hubiera escrito. */
    public static final String AI_AUDIO_ENABLED = "AI_AUDIO_ENABLED";
    /** Llave de OpenAI para transcribir audios; vacía = la misma del bot (solo sirve si el bot usa OpenAI). */
    public static final String AI_AUDIO_API_KEY = "AI_AUDIO_API_KEY";
    /** true = el bot ve las fotos que manda el cliente (el modelo debe aceptar imágenes). */
    public static final String AI_VISION_ENABLED = "AI_VISION_ENABLED";
    /** OPENAI, ANTHROPIC u OPENAI_COMPATIBLE (cualquier API con el formato /chat/completions de OpenAI). */
    public static final String AI_PROVIDER = "AI_PROVIDER";
    public static final String AI_API_KEY = "AI_API_KEY";
    public static final String AI_MODEL = "AI_MODEL";
    public static final String AI_BASE_URL = "AI_BASE_URL";
    public static final String AI_SYSTEM_PROMPT = "AI_SYSTEM_PROMPT";
    public static final String AI_MAX_HISTORY = "AI_MAX_HISTORY";
    public static final String AI_HANDOFF_KEYWORDS = "AI_HANDOFF_KEYWORDS";
    /** Respuestas del bot por cliente en la última hora; al llegar, pasa a asesor (cuida el gasto de IA). 0 = sin límite. */
    public static final String AI_MAX_REPLIES_PER_HOUR = "AI_MAX_REPLIES_PER_HOUR";
    public static final String AI_STORE_INFO = "AI_STORE_INFO";
    /** Mensaje con los datos que se piden para tomar un pedido; el bot lo manda tal cual. */
    public static final String AI_ORDER_FORM = "AI_ORDER_FORM";
    /** Una regla por línea, «si el cliente… → haz esto». Va en el prompt antes que la guía general. */
    public static final String AI_SPECIAL_CASES = "AI_SPECIAL_CASES";
    /** Red social con la que el bot crea las ventas en línea: WHATSAPP (WhatsApp 1) o WHATSAPP_2. */
    public static final String ORDER_SOCIAL_NETWORK = "WA_ORDER_SOCIAL_NETWORK";
    /** Conversaciones cortas bien contestadas para que el bot imite el estilo («Cliente: …» / «Tú: …»). */
    public static final String AI_EXAMPLES = "AI_EXAMPLES";
    /** Minutos que el bot se calla en un chat después de que una asesora contesta (app o sistema). 0 = no se calla. */
    public static final String ADVISOR_PAUSE_MINUTES = "ADVISOR_PAUSE_MINUTES";
    /** Precio en US$ por millón de tokens de entrada / salida del modelo actual (para estimar el costo de IA). */
    public static final String AI_PRICE_INPUT_PER_M = "AI_PRICE_INPUT_PER_M";
    public static final String AI_PRICE_OUTPUT_PER_M = "AI_PRICE_OUTPUT_PER_M";
    /** Precio de Meta en US$ por plantilla entregada, de utilidad (factura) y de marketing (ofertas y campañas). */
    public static final String MSG_PRICE_UTILITY_USD = "MSG_PRICE_UTILITY_USD";
    public static final String MSG_PRICE_MARKETING_USD = "MSG_PRICE_MARKETING_USD";
    /** Días después de un mensaje en que una compra del mismo celular cuenta como venta generada. */
    public static final String RESULTS_ATTRIBUTION_DAYS = "RESULTS_ATTRIBUTION_DAYS";
    /** Desde qué día se cuenta el perfil de compradores (aaaa-mm-dd): cuando el remarketing ya llegaba a todos los kioscos. */
    public static final String RESULTS_DEMOGRAPHICS_FROM = "RESULTS_DEMOGRAPHICS_FROM";
    private static final String DEMOGRAPHICS_FROM_DEFAULT = "2026-12-14";
    /** Código de cliente (el de la garantía) como descuento en la siguiente compra. Siempre con el mismo celular. */
    public static final String CODE_DISCOUNT_ENABLED = "CODE_DISCOUNT_ENABLED";
    /** PERCENT o AMOUNT. */
    public static final String CODE_DISCOUNT_TYPE = "CODE_DISCOUNT_TYPE";
    public static final String CODE_DISCOUNT_VALUE = "CODE_DISCOUNT_VALUE";
    /** Compra mínima en Q (0 = sin mínimo). */
    public static final String CODE_MIN_PURCHASE = "CODE_MIN_PURCHASE";
    /** Días que vale el código desde la compra original (0 = no vence). */
    public static final String CODE_VALID_DAYS = "CODE_VALID_DAYS";
    /** Veces que se puede usar (0 = sin límite). */
    public static final String CODE_MAX_USES = "CODE_MAX_USES";
    /** true = se suma a la promoción vigente; false = se aplica el que dé más descuento. */
    public static final String CODE_COMBINES_PROMOS = "CODE_COMBINES_PROMOS";
    /** Prefijo de los códigos nuevos (FOS → FOS-7K3P). */
    public static final String CODE_PREFIX = "CODE_PREFIX";
    /** Descuento de cumpleaños: saludo por WhatsApp y descuento en kiosco con el código del cliente, una vez al año. */
    public static final String BIRTHDAY_ENABLED = "BIRTHDAY_ENABLED";
    /** Porcentaje del descuento de cumpleaños. */
    public static final String BIRTHDAY_DISCOUNT_VALUE = "BIRTHDAY_DISCOUNT_VALUE";
    /** Días antes y después del cumpleaños en que vale el descuento. */
    public static final String BIRTHDAY_DAYS_BEFORE = "BIRTHDAY_DAYS_BEFORE";
    public static final String BIRTHDAY_DAYS_AFTER = "BIRTHDAY_DAYS_AFTER";
    /** Hora (de Guatemala) desde la que sale el saludo el primer día en que vale el descuento. */
    public static final String BIRTHDAY_SEND_HOUR = "BIRTHDAY_SEND_HOUR";
    public static final String BIRTHDAY_TEMPLATE = "BIRTHDAY_TEMPLATE";
    public static final String BIRTHDAY_TEMPLATE_LANG = "BIRTHDAY_TEMPLATE_LANG";

    // --- Avisos al cliente de la tienda en línea (plantillas aprobadas en Meta) ----------------------------------
    /** Aviso «recibimos tu pedido» al entrar un pedido de la página. */
    public static final String STORE_NOTIFY_ORDER = "STORE_NOTIFY_ORDER";
    public static final String STORE_ORDER_TEMPLATE = "STORE_ORDER_TEMPLATE";
    /** Aviso «va en camino» cuando el pedido de la página ya tiene guía. */
    public static final String STORE_NOTIFY_GUIDE = "STORE_NOTIFY_GUIDE";
    public static final String STORE_GUIDE_TEMPLATE = "STORE_GUIDE_TEMPLATE";
    public static final String STORE_TEMPLATE_LANG = "STORE_TEMPLATE_LANG";
    /** Texto (borrador) de cada plantilla; vacío = el de fábrica. Va a Meta solo al mandarlo a aprobación. */
    public static final String STORE_ORDER_TEMPLATE_TEXT = "STORE_ORDER_TEMPLATE_TEXT";
    public static final String STORE_GUIDE_TEMPLATE_TEXT = "STORE_GUIDE_TEMPLATE_TEXT";
    /**
     * Al entrar el pedido, el bot le pide al cliente lo que falta para confirmarlo: con tarjeta, el número de
     * autorización; contra entrega, que confirme su dirección. Encendido, sale en lugar de «recibimos tu pedido».
     */
    public static final String STORE_NOTIFY_ASK_CARD = "STORE_NOTIFY_ASK_CARD";
    public static final String STORE_ASK_CARD_TEMPLATE = "STORE_ASK_CARD_TEMPLATE";
    public static final String STORE_ASK_CARD_TEMPLATE_TEXT = "STORE_ASK_CARD_TEMPLATE_TEXT";
    public static final String STORE_NOTIFY_ASK_COD = "STORE_NOTIFY_ASK_COD";
    public static final String STORE_ASK_COD_TEMPLATE = "STORE_ASK_COD_TEMPLATE";
    public static final String STORE_ASK_COD_TEMPLATE_TEXT = "STORE_ASK_COD_TEMPLATE_TEXT";
    /** Aviso «tu pedido ha sido confirmado», al confirmarlo venta en línea. */
    public static final String STORE_NOTIFY_CONFIRMED = "STORE_NOTIFY_CONFIRMED";
    public static final String STORE_CONFIRMED_TEMPLATE = "STORE_CONFIRMED_TEMPLATE";
    public static final String STORE_CONFIRMED_TEMPLATE_TEXT = "STORE_CONFIRMED_TEMPLATE_TEXT";
    public static final String STORE_EMAIL_CONFIRMED = "STORE_EMAIL_CONFIRMED";
    /** Aviso por WhatsApp «tu pedido fue cancelado»: al descartarlo o al cancelar/anular la venta. */
    public static final String STORE_NOTIFY_CANCELLED = "STORE_NOTIFY_CANCELLED";
    public static final String STORE_CANCELLED_TEMPLATE = "STORE_CANCELLED_TEMPLATE";
    public static final String STORE_CANCELLED_TEMPLATE_TEXT = "STORE_CANCELLED_TEMPLATE_TEXT";
    /** Recordatorio a quien dejó el pedido sin terminar: lo manda una persona desde «Sin terminar», no sale solo. */
    public static final String STORE_UNPAID_TEMPLATE = "STORE_UNPAID_TEMPLATE";
    public static final String STORE_UNPAID_TEMPLATE_TEXT = "STORE_UNPAID_TEMPLATE_TEXT";
    /** Recordatorio manual a quien pidió por el chat y no ha mandado su boleta, transferencia o autorización. */
    public static final String STORE_ASK_PAY_TEMPLATE = "STORE_ASK_PAY_TEMPLATE";
    public static final String STORE_ASK_PAY_TEMPLATE_TEXT = "STORE_ASK_PAY_TEMPLATE_TEXT";
    /** Correo «tu pedido fue cancelado»: al descartarlo antes de confirmar o al cancelar/anular la venta. */
    public static final String STORE_EMAIL_CANCELLED = "STORE_EMAIL_CANCELLED";
    /** Correos al cliente de la tienda (salen por el SMTP de Core y quedan en store_email_log). */
    public static final String STORE_EMAIL_ORDER = "STORE_EMAIL_ORDER";
    public static final String STORE_EMAIL_GUIDE = "STORE_EMAIL_GUIDE";
    /** Correo con la factura electrónica, solo a quien la pidió con NIT. */
    public static final String STORE_EMAIL_INVOICE = "STORE_EMAIL_INVOICE";
    /** WhatsApp con la factura al emitir la FEL de una venta en línea (plantilla, o texto si escribió hace menos de 24 h). */
    public static final String STORE_NOTIFY_INVOICE = "STORE_NOTIFY_INVOICE";
    public static final String STORE_INVOICE_TEMPLATE = "STORE_INVOICE_TEMPLATE";
    public static final String STORE_INVOICE_TEMPLATE_TEXT = "STORE_INVOICE_TEMPLATE_TEXT";
    /** Buzón de salida propio de la tienda (p. ej. pedidos@…), aparte del correo de avisos internos de Core. */
    public static final String STORE_SMTP_HOST = "STORE_SMTP_HOST";
    public static final String STORE_SMTP_PORT = "STORE_SMTP_PORT";
    public static final String STORE_SMTP_USER = "STORE_SMTP_USER";
    public static final String STORE_SMTP_PASSWORD = "STORE_SMTP_PASSWORD";
    public static final String STORE_SMTP_FROM_NAME = "STORE_SMTP_FROM_NAME";

    // --- Facebook Messenger e Instagram (misma app de Meta y mismo webhook que WhatsApp) -------------------------
    /** Id de la página de Facebook de la tienda (entry.id del webhook «page»). */
    public static final String FB_PAGE_ID = "SOCIAL_FB_PAGE_ID";
    /** Token de acceso de la página (permisos pages_messaging, pages_manage_metadata, instagram_manage_messages). */
    public static final String FB_PAGE_TOKEN = "SOCIAL_PAGE_TOKEN";
    /** Id de la cuenta profesional de Instagram ligada a la página (entry.id del webhook «instagram»). */
    public static final String IG_ACCOUNT_ID = "SOCIAL_IG_ACCOUNT_ID";
    /** Id de la app de Meta: los ecos que trae este app_id son mensajes del propio sistema (no de una asesora). */
    public static final String META_APP_ID = "SOCIAL_APP_ID";
    /** Recibir y contestar mensajes de Messenger / Instagram. */
    public static final String MESSENGER_ENABLED = "SOCIAL_MESSENGER_ENABLED";
    public static final String INSTAGRAM_ENABLED = "SOCIAL_INSTAGRAM_ENABLED";
    /** El bot contesta en Messenger / Instagram (si no, los mensajes quedan para las asesoras). */
    public static final String MESSENGER_BOT = "SOCIAL_MESSENGER_BOT";
    public static final String INSTAGRAM_BOT = "SOCIAL_INSTAGRAM_BOT";

    /** JSON de la cuenta de servicio de Firebase para las notificaciones push de la app móvil (WaPushService). */
    public static final String PUSH_FCM_SERVICE_ACCOUNT = "PUSH_FCM_SERVICE_ACCOUNT";
    public static final Set<String> SECRET_KEYS = Set.of(ACCESS_TOKEN, APP_SECRET, AI_API_KEY, AI_AUDIO_API_KEY, FB_PAGE_TOKEN,
            PUSH_FCM_SERVICE_ACCOUNT, STORE_SMTP_PASSWORD);

    public static final String DEFAULT_SYSTEM_PROMPT = """
            Eres la asesora de ventas en línea de Fossiles, marca guatemalteca de artículos de cuero (cinchos, \
            billeteras, bolsas y accesorios). Atiendes por WhatsApp en español de Guatemala.
            - Las compras en línea tienen 30 días de garantía por defecto de fábrica o error en el pedido.
            - Si no encuentras algo con las herramientas, no lo inventes: dile que lo confirma un asesor.""";

    public static final String DEFAULT_SPECIAL_CASES = """
            Si solo saluda («hola», «buenas», «info») → saluda en una línea y pregúntale qué busca: cincho, billetera o bolsa. No mandes fotos todavía.
            Si pide 20 o más unidades, precio por mayor o es para revender → dile que un asesor le arma el precio por mayor y usa pasar_a_asesor.
            Si pregunta por grabado, iniciales, logo o un diseño a la medida → dile que eso se cotiza aparte con un asesor y usa pasar_a_asesor.
            Si dice que su producto llegó dañado, se rompió o quiere cambio → recuérdale los 30 días de garantía por defecto de fábrica, pídele una foto y usa pasar_a_asesor.
            Si pregunta dónde va su pedido o cuándo le llega uno que ya hizo → usa pasar_a_asesor; no inventes fechas ni estados.
            Si manda foto, audio o video sin texto → dile que no puedes verlo/escucharlo por aquí y pregúntale en una línea qué producto busca.
            Si pide un producto o color que no aparece en las herramientas → dile que no lo manejas así y manda lo más parecido con mostrar_catalogo.
            Si pregunta si es cuero → los productos son de cuero; si pregunta algo del material que no sabes, pásalo a asesor.
            Si está molesto o escribe con groserías → discúlpate en una línea y usa pasar_a_asesor.
            Si ya mandó sus datos de pedido → usa registrar_pedido y dile lo que diga el resultado (contra entrega queda confirmado; depósito y VisaLink los confirma un asesor); no vuelvas a mandar el formulario.""";

    public static final String DEFAULT_EXAMPLES = """
            Cliente: precio
            Tú: ¡Hola! 😊 ¿De qué producto te interesa el precio? Manejamos cinchos, billeteras y bolsas de cuero.

            Cliente: tienen cinchos para caballero café
            Tú: ¡Sí! 👌 Mira estos cinchos café para caballero 👇 ¿Cuál te gusta?

            Cliente: cuanto sale si llevo 3
            Tú: Te lo calculo 😊 ¿Cuáles 3 te gustaron? (y cuando diga cuáles, usa cotizar)

            Cliente: hacen descuento si llevo 2
            Tú: Déjame pasarte con un asesor para ver si te puede ayudar con eso 🙌 En un momento te escribe por aquí.""";

    public static final String DEFAULT_ORDER_FORM = """
            ¡Con muchísimo gusto tomamos tu pedido! 🛍️✨ Por favor lléname y envíame estos datos para coordinar tu envío:

            👤 Nombre completo:
            📍 Dirección exacta: (municipio y departamento)
            🗺️ Indicaciones de entrega: (referencias)
            📱 Celular 1 y Celular 2 (opcional):
            🧾 Datos de factura: (NIT y correo electrónico)
            💳 Forma de pago: (Contra entrega solo efectivo, depósito/transferencia o tarjeta/VisaLink)
            🛍️ Producto: (nombre, color y talla si es cincho)
            🎁 ¿Desea empaque de regalo?: (Sí / No)

            Quedo atento a tus datos para confirmar tu orden 😊📦""";

    private static final Map<String, String> DEFAULTS = new LinkedHashMap<>();

    static {
        DEFAULTS.put(SEND_MODE, "OFF");
        DEFAULTS.put(TEST_PHONES, "");
        DEFAULTS.put(GRAPH_VERSION, "v21.0");
        DEFAULTS.put(ACCESS_TOKEN, "");
        DEFAULTS.put(APP_SECRET, "");
        DEFAULTS.put(VERIFY_TOKEN, "");
        DEFAULTS.put(FB_PAGE_ID, "");
        DEFAULTS.put(FB_PAGE_TOKEN, "");
        DEFAULTS.put(IG_ACCOUNT_ID, "");
        DEFAULTS.put(META_APP_ID, "");
        DEFAULTS.put(MESSENGER_ENABLED, "false");
        DEFAULTS.put(INSTAGRAM_ENABLED, "false");
        DEFAULTS.put(MESSENGER_BOT, "true");
        DEFAULTS.put(INSTAGRAM_BOT, "true");
        DEFAULTS.put(BUSINESS_ACCOUNT_ID, "");
        DEFAULTS.put(KIOSK_PHONE_NUMBER_ID, "");
        DEFAULTS.put(KIOSK_DISPLAY_PHONE, "");
        DEFAULTS.put(ONLINE_PHONE_NUMBER_ID, "");
        DEFAULTS.put(ONLINE_DISPLAY_PHONE, "");
        DEFAULTS.put(PUBLIC_BASE_URL, "");
        DEFAULTS.put(CATALOG_ID, "");
        DEFAULTS.put(CATALOG_LINK, "");
        DEFAULTS.put(INVOICE_ENABLED, "false");
        DEFAULTS.put(INVOICE_TEMPLATE, "factura_garantia");
        DEFAULTS.put(INVOICE_TEMPLATE_LANG, "es");
        DEFAULTS.put(WARRANTY_MONTHS, "3");
        DEFAULTS.put(KIOSK_HOURS, "10:00 a. m. a 8:00 p. m.");
        DEFAULTS.put(CROSS_SELL_ENABLED, "false");
        DEFAULTS.put(CROSS_SELL_DELAY_DAYS, "7");
        DEFAULTS.put(CROSS_SELL_SEND_HOUR, "11");
        DEFAULTS.put(KIOSK_PILOT_IDS, "");
        DEFAULTS.put(CROSS_SELL_TEMPLATE, "oferta_combina");
        DEFAULTS.put(CROSS_SELL_TEMPLATE_LANG, "es");
        DEFAULTS.put(AI_ENABLED, "false");
        DEFAULTS.put(AI_TEST_ONLY, "true");
        DEFAULTS.put(AI_AUDIO_ENABLED, "false");
        DEFAULTS.put(AI_AUDIO_API_KEY, "");
        DEFAULTS.put(AI_VISION_ENABLED, "false");
        DEFAULTS.put(AI_PROVIDER, "OPENAI");
        DEFAULTS.put(AI_API_KEY, "");
        DEFAULTS.put(PUSH_FCM_SERVICE_ACCOUNT, "");
        DEFAULTS.put(AI_MODEL, "");
        DEFAULTS.put(AI_BASE_URL, "");
        DEFAULTS.put(AI_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT);
        DEFAULTS.put(AI_MAX_HISTORY, "12");
        DEFAULTS.put(AI_HANDOFF_KEYWORDS, "asesor,humano,persona real,reclamo,queja");
        DEFAULTS.put(AI_MAX_REPLIES_PER_HOUR, "30");
        DEFAULTS.put(AI_STORE_INFO, "");
        DEFAULTS.put(AI_ORDER_FORM, DEFAULT_ORDER_FORM);
        DEFAULTS.put(AI_SPECIAL_CASES, DEFAULT_SPECIAL_CASES);
        DEFAULTS.put(ORDER_SOCIAL_NETWORK, "WHATSAPP");
        DEFAULTS.put(AI_EXAMPLES, DEFAULT_EXAMPLES);
        DEFAULTS.put(ADVISOR_PAUSE_MINUTES, "120");
        DEFAULTS.put(AI_PRICE_INPUT_PER_M, "");
        DEFAULTS.put(AI_PRICE_OUTPUT_PER_M, "");
        DEFAULTS.put(MSG_PRICE_UTILITY_USD, "");
        DEFAULTS.put(MSG_PRICE_MARKETING_USD, "");
        DEFAULTS.put(RESULTS_ATTRIBUTION_DAYS, "14");
        DEFAULTS.put(RESULTS_DEMOGRAPHICS_FROM, DEMOGRAPHICS_FROM_DEFAULT);
        DEFAULTS.put(CODE_DISCOUNT_ENABLED, "false");
        DEFAULTS.put(CODE_DISCOUNT_TYPE, "PERCENT");
        DEFAULTS.put(CODE_DISCOUNT_VALUE, "10");
        DEFAULTS.put(CODE_MIN_PURCHASE, "0");
        DEFAULTS.put(CODE_VALID_DAYS, "90");
        DEFAULTS.put(CODE_MAX_USES, "1");
        DEFAULTS.put(CODE_COMBINES_PROMOS, "false");
        DEFAULTS.put(CODE_PREFIX, "FOS");
        DEFAULTS.put(BIRTHDAY_ENABLED, "false");
        DEFAULTS.put(BIRTHDAY_DISCOUNT_VALUE, "15");
        DEFAULTS.put(BIRTHDAY_DAYS_BEFORE, "0");
        DEFAULTS.put(BIRTHDAY_DAYS_AFTER, "7");
        DEFAULTS.put(BIRTHDAY_SEND_HOUR, "9");
        DEFAULTS.put(BIRTHDAY_TEMPLATE, "feliz_cumpleanos");
        DEFAULTS.put(BIRTHDAY_TEMPLATE_LANG, "es");
        DEFAULTS.put(STORE_NOTIFY_ORDER, "false");
        DEFAULTS.put(STORE_ORDER_TEMPLATE, "pedido_recibido");
        DEFAULTS.put(STORE_NOTIFY_GUIDE, "false");
        DEFAULTS.put(STORE_GUIDE_TEMPLATE, "pedido_en_camino");
        DEFAULTS.put(STORE_TEMPLATE_LANG, "es");
        DEFAULTS.put(STORE_ORDER_TEMPLATE_TEXT, "");
        DEFAULTS.put(STORE_GUIDE_TEMPLATE_TEXT, "");
        DEFAULTS.put(STORE_NOTIFY_ASK_CARD, "false");
        DEFAULTS.put(STORE_ASK_CARD_TEMPLATE, "pedido_pide_autorizacion");
        DEFAULTS.put(STORE_ASK_CARD_TEMPLATE_TEXT, "");
        DEFAULTS.put(STORE_NOTIFY_ASK_COD, "false");
        DEFAULTS.put(STORE_ASK_COD_TEMPLATE, "pedido_confirma_direccion");
        DEFAULTS.put(STORE_ASK_COD_TEMPLATE_TEXT, "");
        DEFAULTS.put(STORE_NOTIFY_CONFIRMED, "false");
        DEFAULTS.put(STORE_CONFIRMED_TEMPLATE, "pedido_confirmado");
        DEFAULTS.put(STORE_CONFIRMED_TEMPLATE_TEXT, "");
        DEFAULTS.put(STORE_EMAIL_CONFIRMED, "false");
        DEFAULTS.put(STORE_NOTIFY_CANCELLED, "false");
        DEFAULTS.put(STORE_CANCELLED_TEMPLATE, "pedido_cancelado");
        DEFAULTS.put(STORE_CANCELLED_TEMPLATE_TEXT, "");
        DEFAULTS.put(STORE_UNPAID_TEMPLATE, "pedido_sin_terminar");
        DEFAULTS.put(STORE_UNPAID_TEMPLATE_TEXT, "");
        DEFAULTS.put(STORE_ASK_PAY_TEMPLATE, "pedido_pide_boleta");
        DEFAULTS.put(STORE_ASK_PAY_TEMPLATE_TEXT, "");
        DEFAULTS.put(STORE_EMAIL_CANCELLED, "false");
        DEFAULTS.put(STORE_EMAIL_ORDER, "false");
        DEFAULTS.put(STORE_EMAIL_GUIDE, "false");
        DEFAULTS.put(STORE_EMAIL_INVOICE, "false");
        DEFAULTS.put(STORE_NOTIFY_INVOICE, "true");
        DEFAULTS.put(STORE_INVOICE_TEMPLATE, "factura_en_linea");
        DEFAULTS.put(STORE_INVOICE_TEMPLATE_TEXT, "");
        DEFAULTS.put(STORE_SMTP_HOST, "");
        DEFAULTS.put(STORE_SMTP_PORT, "465");
        DEFAULTS.put(STORE_SMTP_USER, "");
        DEFAULTS.put(STORE_SMTP_PASSWORD, "");
        DEFAULTS.put(STORE_SMTP_FROM_NAME, "Fossiles");
    }

    private final JdbcTemplate jdbc;

    public boolean tablesReady() {
        // Una vez creadas, las tablas no desaparecen: se recuerda el «sí» y no se vuelve a consultar el catálogo
        // (antes eran dos consultas por cada ajuste leído, en todas las pantallas y en cada mensaje del bot).
        if (tablesExist) {
            return true;
        }
        try {
            Boolean exists = jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'wa_message')",
                    Boolean.class);
            tablesExist = Boolean.TRUE.equals(exists);
            return tablesExist;
        } catch (Exception ex) {
            return false;
        }
    }

    private volatile boolean tablesExist;

    /** Todos los valores efectivos (los guardados encima de los valores por defecto). */
    public Map<String, String> all() {
        Map<String, String> values = new LinkedHashMap<>(DEFAULTS);
        if (!tablesReady()) {
            return values;
        }
        for (Map<String, Object> row : jdbc.queryForList("SELECT setting_key, setting_value FROM " + TABLE)) {
            Object key = row.get("setting_key");
            if (key != null) {
                Object value = row.get("setting_value");
                values.put(key.toString(), value != null ? value.toString() : "");
            }
        }
        return values;
    }

    public String get(String key) {
        if (!tablesReady()) {
            return DEFAULTS.getOrDefault(key, "");
        }
        List<String> values = jdbc.queryForList(
                "SELECT setting_value FROM " + TABLE + " WHERE setting_key = ?", String.class, key);
        if (values.isEmpty() || values.get(0) == null) {
            return DEFAULTS.getOrDefault(key, "");
        }
        return values.get(0);
    }

    /** ¿El módulo funciona en este kiosco? Con la lista vacía funciona en todos. */
    public boolean kioskAllowed(Long kioskLocationId) {
        String raw = get(KIOSK_PILOT_IDS);
        if (raw == null || raw.isBlank()) {
            return true;
        }
        if (kioskLocationId == null) {
            return false;
        }
        for (String part : raw.split(",")) {
            if (part.trim().equals(String.valueOf(kioskLocationId))) {
                return true;
            }
        }
        return false;
    }

    public boolean getBool(String key) {
        return "true".equalsIgnoreCase(get(key).trim());
    }

    public int getInt(String key, int fallback) {
        try {
            return Integer.parseInt(get(key).trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    /** Fecha de corte del perfil de compradores; con un valor guardado ilegible usa la de siempre. */
    public LocalDate demographicsFrom() {
        try {
            return LocalDate.parse(get(RESULTS_DEMOGRAPHICS_FROM).trim());
        } catch (DateTimeParseException ex) {
            return LocalDate.parse(DEMOGRAPHICS_FROM_DEFAULT);
        }
    }

    private static String validDemographicsFrom(String value) throws BusinessException {
        if (value.isEmpty()) {
            return DEMOGRAPHICS_FROM_DEFAULT;
        }
        try {
            LocalDate date = LocalDate.parse(value);
            if (!date.isAfter(LocalDate.now(ZoneId.of("America/Guatemala")))) {
                return date.toString();
            }
        } catch (DateTimeParseException ex) {
            // cae al mensaje de abajo
        }
        throw new BusinessException("Fecha de inicio del perfil de compradores inválida: use una fecha que no sea futura.");
    }

    /** ¿Los pedidos del bot son de verdad? Solo con envío LIVE y el bot abierto a todos (no «solo números de prueba»). */
    public boolean botOrdersLive() {
        return "LIVE".equals(sendMode()) && !getBool(AI_TEST_ONLY);
    }

    /** Igual, pero un chat que el asesor le dio al bot (etiqueta BOT_ATIENDE) es de un cliente real: su pedido cuenta. */
    public boolean botOrdersLive(Long contactId) {
        if (!"LIVE".equals(sendMode())) {
            return false;
        }
        if (!getBool(AI_TEST_ONLY)) {
            return true;
        }
        if (contactId == null) {
            return false;
        }
        try {
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_contact WHERE id = ? AND tags LIKE ?", Integer.class,
                    contactId, "%," + WaStore.TAG_BOT_CHAT + ",%");
            return n != null && n > 0;
        } catch (Exception ex) {
            return false;
        }
    }

    public String sendMode() {
        String mode = get(SEND_MODE).trim().toUpperCase(Locale.ROOT);
        return Set.of("OFF", "TEST", "LIVE").contains(mode) ? mode : "OFF";
    }

    /** Valores para la pantalla: secretos enmascarados + bandera de si están configurados. */
    public Map<String, Object> forDisplay() {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, String> values = all();
        Map<String, String> display = new LinkedHashMap<>();
        Map<String, Boolean> secretsSet = new HashMap<>();
        values.forEach((key, value) -> {
            if (key.startsWith(INTERNAL_PREFIX)) {
                return;
            }
            if (SECRET_KEYS.contains(key)) {
                secretsSet.put(key, value != null && !value.isBlank());
                display.put(key, mask(value));
            } else {
                display.put(key, value);
            }
        });
        result.put("values", display);
        result.put("secretsSet", secretsSet);
        result.put("tablesReady", tablesReady());
        return result;
    }

    /**
     * Guarda solo las claves conocidas. Un secreto vacío o enmascarado (con •) no se toca, para que el front pueda
     * reenviar el formulario sin borrar el token.
     */
    public void update(Map<String, String> changes, Long userId) throws BusinessException {
        if (!tablesReady()) {
            throw new BusinessException("Falta ejecutar scripts/produccion-whatsapp-chatbot/01-antes-del-back-tablas-y-permisos.sql.");
        }
        if (changes == null) {
            return;
        }
        for (Map.Entry<String, String> entry : changes.entrySet()) {
            String key = entry.getKey();
            if (!DEFAULTS.containsKey(key)) {
                continue;
            }
            String value = entry.getValue() == null ? "" : entry.getValue().trim();
            if (SECRET_KEYS.contains(key) && (value.isEmpty() || value.contains("•"))) {
                continue;
            }
            if (SEND_MODE.equals(key) && !Set.of("OFF", "TEST", "LIVE").contains(value.toUpperCase(Locale.ROOT))) {
                throw new BusinessException("Modo de envío inválido: use OFF, TEST o LIVE.");
            }
            if (RESULTS_DEMOGRAPHICS_FROM.equals(key)) {
                value = validDemographicsFrom(value);
            }
            upsert(key, value, userId);
        }
    }

    /** Estado que guarda el propio sistema (p. ej. qué productos ya están en el catálogo de Meta). */
    public void setInternal(String key, String value) {
        if (key.startsWith(INTERNAL_PREFIX) && tablesReady()) {
            upsert(key, value == null ? "" : value, null);
        }
    }

    /** Borra un secreto explícitamente (botón «quitar»). */
    public void clearSecret(String key, Long userId) throws BusinessException {
        if (!SECRET_KEYS.contains(key)) {
            throw new BusinessException("Clave desconocida.");
        }
        upsert(key, "", userId);
    }

    private void upsert(String key, String value, Long userId) {
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        int updated = jdbc.update("UPDATE " + TABLE + " SET setting_value = ?, updated_by = ?, updated_at = ? "
                + "WHERE setting_key = ?", value, userId, now, key);
        if (updated == 0) {
            jdbc.update("INSERT INTO " + TABLE + " (setting_key, setting_value, updated_by, updated_at) "
                    + "VALUES (?, ?, ?, ?)", key, value, userId, now);
        }
    }

    static String mask(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String trimmed = value.trim();
        if (trimmed.length() <= 8) {
            return "••••";
        }
        return trimmed.substring(0, 4) + "••••" + trimmed.substring(trimmed.length() - 4);
    }
}
