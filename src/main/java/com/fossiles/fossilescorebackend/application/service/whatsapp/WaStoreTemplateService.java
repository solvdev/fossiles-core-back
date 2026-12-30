package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plantillas de los avisos al cliente de la tienda. El texto se escribe en Core y queda como borrador (ajuste);
 * solo va a Meta cuando alguien lo manda a aprobación: se crea la plantilla o, si ya existe, se le cambia el texto.
 * Las variables son fijas por aviso ({{1}}, {{2}}…) porque {@link WaStoreOrderNotifier} manda esos datos en ese orden.
 */
@Service
@RequiredArgsConstructor
public class WaStoreTemplateService {

    /** Aviso → ajustes del nombre y del texto, qué es cada variable y un ejemplo por variable (Meta lo exige). */
    private record Def(String key, String title, String nameSetting, String textSetting, List<String> variables,
                       List<String> example, String category) {
        Def(String key, String title, String nameSetting, String textSetting, List<String> variables, List<String> example) {
            this(key, title, nameSetting, textSetting, variables, example, "UTILITY");
        }
    }

    public static final String DEFAULT_ORDER_TEXT = "¡Hola {{1}}! 👋 Recibimos tu pedido *{{2}}* en fossilescorp.com 🛍️\n\n"
            + "💳 Forma de pago: {{3}}\n\n"
            + "En breve te escribiremos por este medio para confirmarlo. ¡Gracias por tu compra! 🤎";
    public static final String DEFAULT_ASK_CARD_TEXT = "¡Hola {{1}}! 👋 Recibimos tu pedido *{{2}}* en fossilescorp.com "
            + "y tu pago con tarjeta por *{{3}}* 🛍️\n\n"
            + "Para confirmarlo, respóndenos por aquí con el *número de autorización* que aparece en tu comprobante de pago 💳\n\n"
            + "¡Gracias por tu compra! 🤎";
    public static final String DEFAULT_ASK_COD_TEXT = "¡Hola {{1}}! 👋 Recibimos tu pedido *{{2}}* en fossilescorp.com "
            + "con pago contra entrega por *{{3}}* 🛍️\n\n"
            + "📍 Lo enviaremos a: {{4}}\n\n"
            + "¿Nos confirmas que los datos están bien? Responde *SÍ* por aquí para confirmarlo ✅";
    public static final String DEFAULT_GUIDE_TEXT = "¡Hola {{1}}! 📦 Tu pedido *{{2}}* de Fossiles ya va en camino 🚚\n\n"
            + "🚛 Transporte: {{3}}\n"
            + "🔎 Número de guía: *{{4}}*\n\n"
            + "Puedes ver cómo va en fossilescorp.com/seguimiento";

    public static final String DEFAULT_CONFIRMED_TEXT = "¡Hola {{1}}! ✅ Tu pedido *{{2}}* de Fossiles ha sido confirmado 🎉\n\n"
            + "Ya lo estamos preparando. Te avisaremos por este medio cuando vaya en camino 🚚\n\n"
            + "¡Gracias por tu compra! 🤎";

    public static final String DEFAULT_CANCELLED_TEXT = "Hola {{1}}, te avisamos que tu pedido *{{2}}* de Fossiles fue cancelado ❌\n\n"
            + "Si fue un error o quieres hacerlo de nuevo, escríbenos por este medio y con gusto te ayudamos 🤎";

    /** Recordatorio de pedido sin terminar. Para Meta es de Marketing (invita a comprar), no de Utilidad. */
    public static final String DEFAULT_UNPAID_TEXT = "¡Hola {{1}}! 👋 Te saludamos de *Fossiles* 🤎\n\n"
            + "Vimos que dejaste tu pedido a medias en nuestra página 🛍️\n"
            + "✨ {{2}}\n\n"
            + "¡Todavía te lo tenemos guardado! Termínalo aquí en un momento 👇\n"
            + "{{3}}\n\n"
            + "¿Tienes alguna duda de talla, color o envío? Responde este mensaje y con gusto te ayudamos 😊";

    public static final String DEFAULT_ASK_PAY_TEXT = "¡Hola {{1}}! 👋 Te saludamos de *Fossiles* 🤎\n\n"
            + "Tu pedido por *{{2}}* ya está registrado y solo falta confirmar tu pago 🛍️\n\n"
            + "Para confirmarlo, respóndenos por aquí con el *{{3}}* o la foto de tu comprobante 🧾\n\n"
            + "Si todavía no has hecho el pago, escríbenos y con gusto te ayudamos 😊";

    public static final String DEFAULT_INVOICE_TEXT = "¡Hola {{1}}! 🧾 Aquí está la factura electrónica de tu compra en *Fossiles*.\n\n"
            + "🧾 *Factura:* {{2}}\n💰 *Total:* {{3}}\n\n"
            + "👉 Toca el botón para verla, descargarla o imprimirla.\n\n¡Gracias por tu compra! 🤎";

    /** Botón de URL que lleva la plantilla además del texto: lo que dice, y un enlace de muestra (Meta lo exige). */
    private record Button(String label, String exampleUrl) {
    }

    /** Avisos con botón. El enlace de cada mensaje lo pone {@link WaStoreOrderNotifier} como parámetro {@code BTN:}. */
    private static final Map<String, Button> BUTTONS = Map.of(
            "INVOICE", new Button("Ver factura", WaStoreOrderNotifier.INVOICE_URL + "A1B2C3D4-E5F6-4A7B-8C9D-0E1F2A3B4C5D"));

    private static final List<Def> DEFS = List.of(
            new Def("ORDER", "Recibimos tu pedido", WaSettingsService.STORE_ORDER_TEMPLATE,
                    WaSettingsService.STORE_ORDER_TEMPLATE_TEXT,
                    List.of("nombre", "número de pedido", "forma de pago"),
                    List.of("María", "W261221-C8102C99", "pago contra entrega")),
            new Def("ASK_CARD", "Pedir el número de autorización", WaSettingsService.STORE_ASK_CARD_TEMPLATE,
                    WaSettingsService.STORE_ASK_CARD_TEMPLATE_TEXT,
                    List.of("nombre", "número de pedido", "total"),
                    List.of("María", "W261221-C8102C99", "Q 334.00")),
            new Def("ASK_COD", "Pedir que confirme su dirección", WaSettingsService.STORE_ASK_COD_TEMPLATE,
                    WaSettingsService.STORE_ASK_COD_TEMPLATE_TEXT,
                    List.of("nombre", "número de pedido", "total", "dirección de entrega"),
                    List.of("María", "W261221-C8102C99", "Q 334.00", "11 calle 15-25 zona 3, Villa Nueva, Guatemala")),
            new Def("CONFIRMED", "Tu pedido ha sido confirmado", WaSettingsService.STORE_CONFIRMED_TEMPLATE,
                    WaSettingsService.STORE_CONFIRMED_TEMPLATE_TEXT,
                    List.of("nombre", "número de pedido"),
                    List.of("María", "W261221-C8102C99")),
            new Def("GUIDE", "Tu pedido va en camino", WaSettingsService.STORE_GUIDE_TEMPLATE,
                    WaSettingsService.STORE_GUIDE_TEMPLATE_TEXT,
                    List.of("nombre", "número de pedido", "transporte", "número de guía"),
                    List.of("María", "W261221-C8102C99", "Cargo Expreso", "123456789")),
            new Def("CANCELLED", "Tu pedido fue cancelado", WaSettingsService.STORE_CANCELLED_TEMPLATE,
                    WaSettingsService.STORE_CANCELLED_TEMPLATE_TEXT,
                    List.of("nombre", "número de pedido"),
                    List.of("María", "W261221-C8102C99")),
            new Def("UNPAID", "Dejaste tu pedido sin terminar", WaSettingsService.STORE_UNPAID_TEMPLATE,
                    WaSettingsService.STORE_UNPAID_TEMPLATE_TEXT,
                    List.of("nombre", "productos", "enlace para terminar el pedido"),
                    List.of("María", "Bolso Dama Angela, Billetera Edward", "https://fossilescorp.com/carrito"), "MARKETING"),
            new Def("ASK_PAY", "Pedir la boleta o la autorización", WaSettingsService.STORE_ASK_PAY_TEMPLATE,
                    WaSettingsService.STORE_ASK_PAY_TEMPLATE_TEXT,
                    List.of("nombre", "total", "qué número falta"),
                    List.of("María", "Q 317.00", "número de boleta o de transferencia")),
            new Def("INVOICE", "Tu factura electrónica", WaSettingsService.STORE_INVOICE_TEMPLATE,
                    WaSettingsService.STORE_INVOICE_TEMPLATE_TEXT,
                    List.of("nombre", "número de factura", "total"),
                    List.of("María", "A1B2C3D4-1234567890", "Q 619.00")));

    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*(\\d+)\\s*}}");

    private final WhatsAppCloudClient client;
    private final WaSettingsService settings;

    /** El texto del aviso con sus datos puestos: lo que le llega al cliente. */
    public static String render(String text, List<String> params) {
        Matcher m = VARIABLE.matcher(text == null ? "" : text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            int i = Integer.parseInt(m.group(1));
            m.appendReplacement(out, Matcher.quoteReplacement(i >= 1 && i <= params.size() ? params.get(i - 1) : ""));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** Texto guardado del aviso, o el de fábrica si está vacío. */
    public static String text(WaSettingsService settings, String textSetting) {
        String saved = settings.get(textSetting);
        if (saved != null && !saved.isBlank()) {
            return saved.trim();
        }
        if (WaSettingsService.STORE_ASK_CARD_TEMPLATE_TEXT.equals(textSetting)) {
            return DEFAULT_ASK_CARD_TEXT;
        }
        if (WaSettingsService.STORE_ASK_COD_TEMPLATE_TEXT.equals(textSetting)) {
            return DEFAULT_ASK_COD_TEXT;
        }
        if (WaSettingsService.STORE_UNPAID_TEMPLATE_TEXT.equals(textSetting)) {
            return DEFAULT_UNPAID_TEXT;
        }
        if (WaSettingsService.STORE_ASK_PAY_TEMPLATE_TEXT.equals(textSetting)) {
            return DEFAULT_ASK_PAY_TEXT;
        }
        if (WaSettingsService.STORE_INVOICE_TEMPLATE_TEXT.equals(textSetting)) {
            return DEFAULT_INVOICE_TEXT;
        }
        if (WaSettingsService.STORE_CANCELLED_TEMPLATE_TEXT.equals(textSetting)) {
            return DEFAULT_CANCELLED_TEXT;
        }
        if (WaSettingsService.STORE_CONFIRMED_TEMPLATE_TEXT.equals(textSetting)) {
            return DEFAULT_CONFIRMED_TEXT;
        }
        return WaSettingsService.STORE_GUIDE_TEMPLATE_TEXT.equals(textSetting) ? DEFAULT_GUIDE_TEXT : DEFAULT_ORDER_TEXT;
    }

    /** Cómo está cada plantilla en Meta (APPROVED, PENDING, REJECTED… o NO_EXISTE) y el borrador guardado en Core. */
    public List<Map<String, Object>> status() {
        String waba = settings.get(WaSettingsService.BUSINESS_ACCOUNT_ID).trim();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Def d : DEFS) {
            String name = settings.get(d.nameSetting()).trim();
            String text = text(settings, d.textSetting());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", d.key());
            row.put("title", d.title());
            row.put("name", name);
            row.put("text", text);
            row.put("variables", d.variables());
            if (BUTTONS.containsKey(d.key())) {
                row.put("button", BUTTONS.get(d.key()).label());
            }
            row.put("preview", render(text, d.example()));
            row.put("problem", problem(text, d.variables().size()));
            if (waba.isEmpty()) {
                row.put("status", "SIN_DATOS");
                row.put("detail", "Falta el ID de la cuenta de WhatsApp Business (Marketing > WhatsApp > Configuración).");
            } else if (name.isEmpty()) {
                row.put("status", "NO_EXISTE");
            } else {
                Found f = find(waba, name);
                if (f.error() != null) {
                    row.put("status", "ERROR");
                    row.put("detail", f.error());
                } else if (f.node() == null) {
                    row.put("status", "NO_EXISTE");
                } else {
                    row.put("status", f.node().path("status").asText("PENDING"));
                    row.put("category", f.node().path("category").asText(""));
                    String inMeta = bodyText(f.node());
                    row.put("metaText", inMeta);
                    row.put("differs", !normalize(inMeta).equals(normalize(text)));
                    String reason = f.node().path("rejected_reason").asText("");
                    if (!reason.isBlank() && !"NONE".equals(reason)) {
                        row.put("detail", "Motivo de Meta: " + reason);
                    }
                }
            }
            out.add(row);
        }
        return out;
    }

    /**
     * Manda el borrador a aprobación de Meta: crea la plantilla (Utilidad, español) o, si ya existe con ese nombre,
     * le cambia el texto. Meta revisa cada cambio; mientras tanto sigue vigente la versión aprobada.
     */
    public List<Map<String, Object>> submit(String key) throws BusinessException {
        Def d = DEFS.stream().filter(x -> x.key().equalsIgnoreCase(key)).findFirst()
                .orElseThrow(() -> new BusinessException("Aviso desconocido."));
        String waba = settings.get(WaSettingsService.BUSINESS_ACCOUNT_ID).trim();
        if (waba.isEmpty()) {
            throw new BusinessException("Falta el ID de la cuenta de WhatsApp Business (Marketing > WhatsApp > Configuración).");
        }
        String name = settings.get(d.nameSetting()).trim();
        if (!name.matches("[a-z0-9_]{1,80}")) {
            throw new BusinessException("El nombre de la plantilla solo lleva minúsculas, números y guion bajo. Guárdalo primero.");
        }
        String text = text(settings, d.textSetting());
        String problem = problem(text, d.variables().size());
        if (problem != null) {
            throw new BusinessException(problem);
        }
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(Map.of("type", "BODY", "text", text, "example", Map.of("body_text", List.of(d.example()))));
        Button button = BUTTONS.get(d.key());
        if (button != null) {
            // En Meta la URL termina en {{1}}; al enviar, WhatsAppCloudClient manda lo que va después de la última «/».
            String url = button.exampleUrl();
            components.add(Map.of("type", "BUTTONS", "buttons", List.of(Map.of("type", "URL", "text", button.label(),
                    "url", url.substring(0, url.lastIndexOf('/') + 1) + "{{1}}", "example", List.of(url)))));
        }
        Found f = find(waba, name);
        if (f.error() != null) {
            throw new BusinessException("No se pudo consultar Meta. " + f.error());
        }
        WhatsAppCloudClient.GraphResult r;
        if (f.node() == null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", name);
            String lang = settings.get(WaSettingsService.STORE_TEMPLATE_LANG).trim();
            body.put("language", lang.isEmpty() ? "es" : lang);
            body.put("category", d.category());
            body.put("components", components);
            r = client.graphPost(waba + "/message_templates", body);
        } else {
            r = client.graphPost(f.node().path("id").asText(), Map.of("components", components));
        }
        if (!r.ok()) {
            throw new BusinessException("Meta no aceptó la plantilla. " + r.error());
        }
        return status();
    }

    /** Por qué todavía no se puede mandar ese aviso (no existe o no está aprobado en Meta), o null si ya se puede. */
    public String notReady(String key) {
        Def d = DEFS.stream().filter(x -> x.key().equalsIgnoreCase(key)).findFirst().orElse(null);
        String waba = settings.get(WaSettingsService.BUSINESS_ACCOUNT_ID).trim();
        if (d == null || waba.isEmpty()) {
            return "Falta configurar WhatsApp (Marketing > WhatsApp > Configuración).";
        }
        String name = settings.get(d.nameSetting()).trim();
        Found f = name.isEmpty() ? new Found(null, null) : find(waba, name);
        if (f.error() != null) {
            return "No se pudo consultar la plantilla en Meta. " + f.error();
        }
        if (f.node() == null) {
            return "La plantilla «" + d.title() + "» todavía no existe en Meta. Envíala a aprobación en Ajustes y descuentos.";
        }
        String status = f.node().path("status").asText("PENDING");
        return "APPROVED".equals(status) ? null
                : "La plantilla «" + d.title() + "» aún no está aprobada en Meta (" + status + ").";
    }

    /** Por qué Meta rechazaría el texto, o null si está bien. {@code count} = cuántas variables lleva el aviso. */
    static String problem(String text, int count) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) {
            return "Escribe el texto del mensaje.";
        }
        if (t.length() > 1024) {
            return "El texto pasa de 1,024 caracteres (lleva " + t.length() + ").";
        }
        boolean[] seen = new boolean[count + 1];
        Matcher m = VARIABLE.matcher(t);
        while (m.find()) {
            int i = Integer.parseInt(m.group(1));
            if (i < 1 || i > count) {
                return "Este aviso solo tiene las variables {{1}} a {{" + count + "}}; sobra {{" + i + "}}.";
            }
            seen[i] = true;
        }
        for (int i = 1; i <= count; i++) {
            if (!seen[i]) {
                return "Falta la variable {{" + i + "}} en el texto.";
            }
        }
        if (t.startsWith("{{") || t.endsWith("}}")) {
            return "Meta no acepta que el texto empiece o termine con una variable.";
        }
        if (t.contains("\n\n\n") || t.contains("\t") || t.contains("    ")) {
            return "Meta no acepta más de dos saltos de línea seguidos, tabulaciones ni más de 4 espacios seguidos.";
        }
        return null;
    }

    private record Found(JsonNode node, String error) {
    }

    private Found find(String waba, String name) {
        WhatsAppCloudClient.GraphResult r = client.graphGet(waba + "/message_templates?name=" + name
                + "&fields=id,name,status,language,category,rejected_reason,components&limit=20");
        if (!r.ok()) {
            return new Found(null, r.error());
        }
        for (JsonNode t : r.json().path("data")) {
            if (name.equals(t.path("name").asText())) { // Meta busca por «contiene»: se exige el nombre exacto
                return new Found(t, null);
            }
        }
        return new Found(null, null);
    }

    private static String bodyText(JsonNode template) {
        for (JsonNode c : template.path("components")) {
            if ("BODY".equalsIgnoreCase(c.path("type").asText())) {
                return c.path("text").asText("");
            }
        }
        return "";
    }

    private static String normalize(String s) {
        return s == null ? "" : s.replace("\r\n", "\n").trim();
    }
}
