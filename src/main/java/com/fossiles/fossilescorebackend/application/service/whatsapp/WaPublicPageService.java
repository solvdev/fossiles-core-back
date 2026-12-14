package com.fossiles.fossilescorebackend.application.service.whatsapp;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * Página pública (sin login) que recibe el cliente por WhatsApp: su factura, el detalle de lo que compró, la garantía y
 * el enlace al verificador de la SAT. Se llega solo con el token aleatorio de wa_warranty.
 */
@Service
@RequiredArgsConstructor
public class WaPublicPageService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final WaCustomerCodeService codes;

    @Value("${fel.emission.nit-emisor:}")
    private String nitEmisor;

    public String warrantyHtml(String token) {
        if (token == null || !token.matches("[a-f0-9]{16,64}") || !settings.tablesReady()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT w.*, s.sale_date, s.customer_tax_id, s.fel_uuid AS sale_uuid, "
                + "s.total_amount AS sale_total, l.name AS kiosk_name FROM wa_warranty w "
                + "JOIN kiosk_sale s ON s.id = w.kiosk_sale_id LEFT JOIN locations l ON l.id = s.kiosk_location_id "
                + "WHERE w.token = ?", token);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> w = rows.get(0);
        List<Map<String, Object>> items = jdbc.queryForList("SELECT product_name, color_name, quantity, line_total "
                + "FROM kiosk_sale_item WHERE kiosk_sale_id = ? ORDER BY id", w.get("kiosk_sale_id"));

        LocalDate ends = w.get("ends_on") instanceof java.sql.Date d ? d.toLocalDate() : null;
        String status = String.valueOf(w.get("status"));
        boolean active = "ACTIVA".equals(status) && ends != null && !ends.isBefore(LocalDate.now());
        String badge = "ANULADA".equals(status) ? "<span class=\"b off\">Anulada</span>"
                : "PENDIENTE_FACTURA".equals(status) ? "<span class=\"b wait\">Factura en proceso</span>"
                : active ? "<span class=\"b on\">Garantía vigente</span>" : "<span class=\"b off\">Garantía vencida</span>";

        StringBuilder rowsHtml = new StringBuilder();
        for (Map<String, Object> it : items) {
            String color = it.get("color_name") == null ? "" : it.get("color_name").toString();
            rowsHtml.append("<tr><td>").append(esc(String.valueOf(it.get("product_name"))))
                    .append(color.isBlank() ? "" : " <small>" + esc(color) + "</small>")
                    .append("</td><td class=\"r\">").append(qty(it.get("quantity")))
                    .append("</td><td class=\"r\">").append(WaKioskRemarketingService.money((BigDecimal) it.get("line_total")))
                    .append("</td></tr>");
        }
        String uuid = w.get("sale_uuid") == null ? null : w.get("sale_uuid").toString();
        String satLink = uuid == null ? "" : com.fossiles.fossilescorebackend.application.service.TaxInvoiceService.isDemoUuid(uuid)
                ? "<a class=\"btn\" target=\"_blank\" rel=\"noopener\" href=\"" + "../factura-prueba/"
                + enc(uuid) + "\">Ver factura (de prueba)</a>"
                + "<p class=\"n\" style=\"text-align:center\">Venta del kiosco de prueba: la factura es de ejemplo y no se envió a la SAT.</p>"
                : "<a class=\"btn\" target=\"_blank\" rel=\"noopener\" style=\"margin-bottom:10px\" "
                + "href=\"https://report.feel.com.gt/ingfacereport/ingfacereport_documento?uuid=" + enc(uuid) + "\">Ver factura</a>"
                + "<a class=\"btn\" target=\"_blank\" rel=\"noopener\" href=\""
                + "https://felpub.c.sat.gob.gt/verificador-web/publico/vistas/verificacionDte.jsf?tipo=autorizacion&amp;numero="
                + enc(uuid) + "&amp;emisor=" + enc(nitEmisor) + "&amp;receptor=" + enc(String.valueOf(w.get("customer_tax_id")))
                + "&amp;monto=" + enc(String.valueOf(w.get("sale_total"))) + "\">Verificar factura en la SAT</a>";
        String saleDate = w.get("sale_date") instanceof java.sql.Date d ? d.toLocalDate().format(DATE) : "";
        String name = w.get("customer_name") == null ? null : w.get("customer_name").toString();

        return """
                <!DOCTYPE html><html lang="es"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1"><title>Fossiles · Factura y garantía</title>
                <style>
                body{margin:0;font-family:-apple-system,Segoe UI,Roboto,sans-serif;background:#f4f1ec;color:#2b2420}
                .w{max-width:560px;margin:0 auto;padding:24px 16px}
                .h{font-size:13px;letter-spacing:.18em;text-transform:uppercase;color:#7a5a3a;font-weight:700}
                h1{font-size:22px;margin:6px 0 16px}
                .c{background:#fff;border-radius:14px;padding:18px;margin-bottom:14px;box-shadow:0 1px 3px rgba(0,0,0,.06)}
                .k{font-size:12px;color:#8a7b70;text-transform:uppercase;letter-spacing:.05em}
                .v{font-size:16px;font-weight:600;margin:2px 0 10px}
                table{width:100%%;border-collapse:collapse;font-size:14px}td{padding:8px 0;border-bottom:1px solid #eee}
                .r{text-align:right;white-space:nowrap}small{color:#8a7b70}
                .t td{border:0;font-weight:700;font-size:16px}
                .b{display:inline-block;padding:4px 10px;border-radius:999px;font-size:13px;font-weight:600}
                .on{background:#e3f4e8;color:#1e7a3e}.off{background:#f6e3e3;color:#a12d2d}.wait{background:#fff3d6;color:#8a6100}
                .btn{display:block;text-align:center;background:#7a5a3a;color:#fff;text-decoration:none;padding:12px;border-radius:10px;font-weight:600}
                .n{font-size:13px;color:#6b5d53;line-height:1.5}
                .x{margin:4px 0 12px;padding-left:18px}.x li{margin-bottom:3px}
                </style></head><body><div class="w">
                <div class="h">Fossiles</div><h1>¡Hola %s! Gracias por tu compra</h1>
                <div class="c"><div class="k">Garantía</div><div class="v">%s</div>
                <div class="k">Vigente hasta</div><div class="v">%s</div>
                %s
                <p class="n">Cubre defectos de fabricación por %s meses desde la compra. Para hacerla válida lleva el producto a
                cualquier kiosco Fossiles y da tu código de cliente o tu celular.</p>
                <div class="k" style="margin-top:14px">La garantía no cubre</div>
                <ul class="n x">
                <li>Desgaste por el uso, raspaduras ni golpes.</li>
                <li>Daño por agua o humedad: el cuero no es impermeable y no está hecho para mojarse.</li>
                <li>Mal uso del producto.</li>
                </ul>
                <div class="k">En cinchos tampoco cubre</div>
                <ul class="n x">
                <li>Agujeros extra hechos después de la compra.</li>
                <li>Cinchos estirados por usarse en una talla que no es la de la persona.</li>
                <li>Hebillas rotas por golpes o mal uso.</li>
                </ul></div>
                <div class="c"><div class="k">Factura</div><div class="v">%s</div>
                <div class="k">Fecha · Kiosco</div><div class="v">%s · %s</div>
                <table>%s<tr class="t"><td>Total</td><td></td><td class="r">%s</td></tr></table></div>
                %s
                </div></body></html>"""
                .formatted(esc(WaKioskRemarketingService.greetingName(name)), badge,
                        ends == null ? "Se activa al certificar la factura" : ends.format(DATE),
                        codeHtml(w.get("code")),
                        settings.getInt(WaSettingsService.WARRANTY_MONTHS, 3),
                        esc(String.valueOf(w.get("invoice_label") == null ? w.get("sale_number") : w.get("invoice_label"))),
                        saleDate, esc(String.valueOf(w.get("kiosk_name"))), rowsHtml,
                        WaKioskRemarketingService.money((BigDecimal) w.get("sale_total")), satLink);
    }

    /** Código de cliente: con él reclama la garantía (y, si está activo, es su descuento en la siguiente compra). */
    private String codeHtml(Object code) {
        if (code == null || code.toString().isBlank()) {
            return "";
        }
        String benefit = codes.enabled()
                ? "<p class=\"n\">Úsalo en tu siguiente compra en cualquier kiosco y llévate " + esc(codes.benefitText())
                + " (solo con este mismo celular).</p>"
                : "";
        return "<div class=\"k\">Tu código de cliente</div><div class=\"v\" style=\"font-size:22px;letter-spacing:.08em\">"
                + esc(code.toString()) + "</div>" + benefit;
    }

    private static String qty(Object value) {
        if (value instanceof BigDecimal b) {
            return b.stripTrailingZeros().toPlainString();
        }
        return String.valueOf(value);
    }

    private static String enc(String v) {
        return URLEncoder.encode(v == null ? "" : v, StandardCharsets.UTF_8);
    }

    private static String esc(String v) {
        if (v == null) {
            return "";
        }
        return v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
