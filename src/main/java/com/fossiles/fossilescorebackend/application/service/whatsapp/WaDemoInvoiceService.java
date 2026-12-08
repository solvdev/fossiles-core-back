package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.service.TaxInvoiceService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Factura de ejemplo del kiosco de prueba: misma forma que la representación gráfica de INFILE, pero con emisor
 * «SOLU», sin NIT ni autorización reales y marcada como prueba en todas partes. Se llega con el UUID de ejemplo
 * (DEMO-…), que es aleatorio; nunca existió ante la SAT.
 */
@Service
@RequiredArgsConstructor
public class WaDemoInvoiceService {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'-06:00'");

    private final JdbcTemplate jdbc;

    /** Logo de SOLU (el de los assets del front, en oscuro para fondo blanco), embebido en la página. */
    private static final String LOGO = loadLogo();

    private static String loadLogo() {
        try (java.io.InputStream in = WaDemoInvoiceService.class.getResourceAsStream("/whatsapp/solu-logo.png")) {
            return in == null ? "" : "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(in.readAllBytes());
        } catch (java.io.IOException ex) {
            return "";
        }
    }

    public String html(String uuid) {
        if (!TaxInvoiceService.isDemoUuid(uuid) || !uuid.matches("DEMO-[0-9A-F-]{36}")) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT t.id, t.customer_tax_id, t.customer_name, t.address, "
                + "t.phone, t.total_amount, t.fel_serie, t.fel_numero, t.fel_certified_at, t.issued_at, t.document_type, "
                + "t.internal_number, l.name AS kiosk_name, l.fel_address_line, l.municipio, l.departamento "
                + "FROM tax_invoice t LEFT JOIN kiosk_sale s ON t.source_type = 'KIOSK_SALE' AND s.id = t.source_id "
                + "LEFT JOIN locations l ON l.id = s.kiosk_location_id WHERE t.fel_uuid = ?", uuid);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> t = rows.get(0);
        List<Map<String, Object>> lines = jdbc.queryForList("SELECT description, quantity, line_total FROM tax_invoice_line "
                + "WHERE tax_invoice_id = ? ORDER BY line_number, id", t.get("id"));

        StringBuilder items = new StringBuilder();
        for (Map<String, Object> line : lines) {
            String description = str(line.get("description"));
            String code = description.contains(" ") ? description.substring(0, description.indexOf(' ')) : "";
            items.append("<tr><td class=\"cod\">").append(esc(code)).append("</td><td class=\"cant\">")
                    .append(qty(line.get("quantity"))).append("</td><td class=\"desc\">").append(esc(description))
                    .append("</td><td class=\"tot\">Q ").append(amount((BigDecimal) line.get("line_total")))
                    .append("</td></tr>");
        }

        BigDecimal total = t.get("total_amount") instanceof BigDecimal b ? b : BigDecimal.ZERO;
        LocalDateTime certified = t.get("fel_certified_at") instanceof java.sql.Timestamp ts ? ts.toLocalDateTime()
                : LocalDateTime.now();
        LocalDate issued = t.get("issued_at") instanceof java.sql.Timestamp ts ? ts.toLocalDateTime().toLocalDate()
                : certified.toLocalDate();
        String kiosk = str(t.get("kiosk_name")).isBlank() ? "KIOSCO DE PRUEBA" : str(t.get("kiosk_name"));
        String place = String.join(", ", java.util.stream.Stream.of(str(t.get("fel_address_line")),
                        str(t.get("municipio")), str(t.get("departamento")))
                .filter(v -> !v.isBlank()).toList());
        String taxId = str(t.get("customer_tax_id")).isBlank() ? "CF" : str(t.get("customer_tax_id"));
        String client = str(t.get("customer_name")).isBlank() ? "CONSUMIDOR FINAL" : str(t.get("customer_name"));
        String docName = "FCAM".equalsIgnoreCase(str(t.get("document_type"))) ? "Factura Cambiaria" : "Factura Electrónica";

        return TEMPLATE.formatted(
                esc(uuid),
                LOGO,
                esc(("SOLU " + kiosk).toUpperCase(Locale.ROOT)),
                esc((place.isBlank() ? "DIRECCIÓN DE PRUEBA, GUATEMALA" : place).toUpperCase(Locale.ROOT)),
                docName,
                esc(str(t.get("fel_serie"))),
                esc(str(t.get("fel_numero"))),
                issued.format(DATE),
                esc(client.toUpperCase(Locale.ROOT)),
                esc(taxId),
                esc(str(t.get("address")).isBlank() ? "Ciudad" : str(t.get("address"))),
                esc(str(t.get("phone"))),
                items,
                esc(toWords(total)),
                amount(total),
                esc(uuid),
                certified.format(STAMP),
                esc(str(t.get("internal_number")).isBlank() ? "PRUEBA" : str(t.get("internal_number"))),
                qrSvg(uuid));
    }

    // ------------------------------------------------------------------ apoyo

    private static String amount(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String qty(Object value) {
        return value instanceof BigDecimal b ? b.stripTrailingZeros().toPlainString() : String.valueOf(value);
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String esc(String v) {
        return v == null ? "" : v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** Cuadro tipo QR solo de adorno (determinístico por UUID); dice PRUEBA encima y no lleva a ningún lado. */
    private static String qrSvg(String seed) {
        int n = 25;
        long h = seed.hashCode();
        StringBuilder cells = new StringBuilder();
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                boolean finder = (x < 7 && y < 7) || (x >= n - 7 && y < 7) || (x < 7 && y >= n - 7);
                boolean on;
                if (finder) {
                    int fx = x >= n - 7 ? x - (n - 7) : x;
                    int fy = y >= n - 7 ? y - (n - 7) : y;
                    on = fx == 0 || fy == 0 || fx == 6 || fy == 6 || (fx >= 2 && fx <= 4 && fy >= 2 && fy <= 4);
                } else {
                    h = h * 6364136223846793005L + 1442695040888963407L;
                    on = ((h >>> 33) & 1) == 1;
                }
                if (on) {
                    cells.append("<rect x=\"").append(x).append("\" y=\"").append(y).append("\" width=\"1\" height=\"1\"/>");
                }
            }
        }
        return "<svg viewBox=\"-1 -1 27 27\" width=\"64\" height=\"64\" shape-rendering=\"crispEdges\">"
                + "<rect x=\"-1\" y=\"-1\" width=\"27\" height=\"27\" fill=\"#fff\"/><g fill=\"#111\">" + cells + "</g></svg>";
    }

    private static final String[] UNITS = {"", "UNO", "DOS", "TRES", "CUATRO", "CINCO", "SEIS", "SIETE", "OCHO", "NUEVE",
            "DIEZ", "ONCE", "DOCE", "TRECE", "CATORCE", "QUINCE", "DIECISÉIS", "DIECISIETE", "DIECIOCHO", "DIECINUEVE",
            "VEINTE", "VEINTIUNO", "VEINTIDÓS", "VEINTITRÉS", "VEINTICUATRO", "VEINTICINCO", "VEINTISÉIS", "VEINTISIETE",
            "VEINTIOCHO", "VEINTINUEVE"};
    private static final String[] TENS = {"", "", "", "TREINTA", "CUARENTA", "CINCUENTA", "SESENTA", "SETENTA",
            "OCHENTA", "NOVENTA"};
    private static final String[] HUNDREDS = {"", "CIENTO", "DOSCIENTOS", "TRESCIENTOS", "CUATROCIENTOS", "QUINIENTOS",
            "SEISCIENTOS", "SETECIENTOS", "OCHOCIENTOS", "NOVECIENTOS"};

    /** 441.45 → «CUATROCIENTOS CUARENTA Y UN QUETZALES CON 45/100», como lo escribe INFILE. */
    static String toWords(BigDecimal total) {
        BigDecimal value = (total == null ? BigDecimal.ZERO : total).setScale(2, RoundingMode.HALF_UP);
        long whole = value.longValue();
        int cents = value.remainder(BigDecimal.ONE).movePointRight(2).abs().intValue();
        String words = whole == 0 ? "CERO" : number(whole).replaceAll("UNO$", "UN");
        return words + (whole == 1 ? " QUETZAL" : " QUETZALES") + " CON " + String.format("%02d", cents) + "/100";
    }

    private static String number(long n) {
        if (n >= 1_000_000) {
            long millions = n / 1_000_000;
            String head = millions == 1 ? "UN MILLÓN" : number(millions).replaceAll("UNO$", "UN") + " MILLONES";
            return (head + " " + (n % 1_000_000 == 0 ? "" : number(n % 1_000_000))).trim();
        }
        if (n >= 1000) {
            long thousands = n / 1000;
            String head = thousands == 1 ? "MIL" : number(thousands).replaceAll("UNO$", "UN") + " MIL";
            return (head + " " + (n % 1000 == 0 ? "" : number(n % 1000))).trim();
        }
        if (n >= 100) {
            if (n == 100) {
                return "CIEN";
            }
            return (HUNDREDS[(int) (n / 100)] + " " + (n % 100 == 0 ? "" : number(n % 100))).trim();
        }
        if (n < 30) {
            return UNITS[(int) n];
        }
        return TENS[(int) (n / 10)] + (n % 10 == 0 ? "" : " Y " + UNITS[(int) (n % 10)]);
    }

    private static final String TEMPLATE = """
            <!DOCTYPE html><html lang="es"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Factura de prueba %s</title>
            <style>
            @page{size:letter;margin:12mm}
            *{box-sizing:border-box}
            body{margin:0;background:#e9e9e9;font-family:Helvetica,Arial,sans-serif;color:#111}
            .bar{position:sticky;top:0;z-index:5;background:#1f2933;color:#fff;font-size:13px;padding:10px 16px;
              display:flex;gap:12px;align-items:center;justify-content:space-between}
            .bar button{background:#fff;color:#1f2933;border:0;border-radius:6px;padding:7px 14px;font-weight:700;cursor:pointer}
            .sheet{position:relative;width:216mm;min-height:279mm;margin:16px auto;background:#fff;padding:12mm 10mm;
              box-shadow:0 2px 10px rgba(0,0,0,.15);overflow:hidden}
            .wm{position:absolute;left:50%%;top:46%%;transform:translate(-50%%,-50%%) rotate(-32deg);font-size:120px;
              font-weight:800;color:rgba(200,30,30,.08);letter-spacing:12px;white-space:nowrap;pointer-events:none}
            .head{display:grid;grid-template-columns:52mm 1fr 76mm;gap:6mm;align-items:start}
            .logo{padding-top:2mm}
            .logo img{display:block;width:50mm;height:auto}
            .logo small{display:block;font-size:10px;letter-spacing:.25em;color:#555;margin-top:6px;
              border-top:1px solid #111827;padding-top:4px}
            .emit .n{font-size:15px;margin-bottom:14px}
            .emit div{font-size:11px;line-height:1.35}
            .doc .t{font-size:11px;text-align:center;margin-bottom:2px}
            .box{border:1px solid #111;border-radius:7px;text-align:center;font-size:11px;overflow:hidden;margin-bottom:8px}
            .box .r{padding:3px}.box .r+.r{border-top:1px solid #111}
            .red{color:#d11;font-size:14px}
            .big{font-size:14px}
            .cli{border:1px solid #111;border-radius:7px;margin-top:6mm;font-size:14px}
            .cli .row{display:grid;grid-template-columns:1fr 66mm;padding:5px 8px}.cli .row+.row{border-top:1px solid #111}
            table{width:100%%;border-collapse:separate;border-spacing:0;margin-top:2mm;border:1px solid #111;border-radius:7px;
              font-size:11px}
            th{font-weight:400;font-size:14px;padding:6px;border-bottom:1px solid #111}
            th+th,td+td{border-left:1px solid #111}
            td{vertical-align:top;padding:4px 6px}
            .cod{width:24mm;text-align:center}.cant{width:23mm;text-align:center}.tot{width:34mm;text-align:right}
            .fill td{height:118mm}
            .notes{font-size:11px;line-height:1.4}.notes .isr{text-align:center;font-size:14px;margin:10px 0 4px}
            .sum{display:grid;grid-template-columns:1fr 34mm;border:1px solid #111;border-radius:7px;margin-top:2mm;font-size:11px}
            .sum .w{padding:4px 6px;display:grid;grid-template-columns:1fr auto;gap:4px}
            .sum .w .l2{grid-column:1/2;font-size:11px}
            .sum .q{border-left:1px solid #111;text-align:right;padding:16px 6px}
            .foot{display:grid;grid-template-columns:1fr auto auto;gap:8mm;align-items:center;margin-top:8mm;font-size:11px}
            .foot .k{display:inline-block;width:34mm}
            .qr{position:relative}.qr span{position:absolute;inset:0;display:flex;align-items:center;justify-content:center;
              font-weight:800;font-size:11px;color:#d11;background:rgba(255,255,255,.55)}
            .felmark{font-weight:800;font-size:26px;color:#111827;line-height:1}.felmark small{display:block;font-size:9px;font-weight:600}
            .legal{margin-top:5mm;border:1px dashed #d11;color:#d11;text-align:center;font-size:11px;font-weight:700;padding:5px;
              border-radius:6px}
            @media print{body{background:#fff}.bar{display:none}.sheet{margin:0;box-shadow:none;width:auto;min-height:0;padding:0}
            .fill td{height:100mm}}
            </style></head><body>
            <div class="bar"><span>Factura de ejemplo del kiosco de prueba · no se envió a la SAT</span>
            <button onclick="window.print()">Imprimir / guardar PDF</button></div>
            <div class="sheet"><div class="wm">PRUEBA</div>
            <div class="head">
              <div class="logo"><img src="%s" alt="SOLU"><small>DEMOSTRACIÓN</small></div>
              <div class="emit"><div class="n">%s</div>
                <div>SOLU, SOCIEDAD ANÓNIMA (DE PRUEBA)</div><div>%s</div><div style="margin-top:12px">NIT: 0000000-0 (PRUEBA)</div></div>
              <div class="doc"><div class="t">DOCUMENTO TRIBUTARIO ELECTRONICO</div>
                <div class="box"><div class="r">%s (PRUEBA)<br>SERIE %s</div><div class="r red">No. %s</div></div>
                <div class="box"><div class="r">FECHA DE EMISION</div><div class="r big">%s</div></div></div>
            </div>
            <div class="cli"><div class="row"><span>CLIENTE:&nbsp; %s</span><span>NIT:&nbsp; %s</span></div>
              <div class="row"><span>DIRECCIÓN:&nbsp; %s</span><span>TEL:&nbsp; %s</span></div></div>
            <table><thead><tr><th>COD.</th><th>CANT.</th><th>DESCRIPCIÓN</th><th>Q TOTAL:</th></tr></thead>
            <tbody>%s
            <tr class="fill"><td></td><td></td><td></td><td></td></tr>
            <tr><td></td><td></td><td class="notes">DOCUMENTO DE PRUEBA – SIN VALIDEZ FISCAL<br>GENERADO PARA DEMOSTRACIÓN
              <div class="isr">Sujeto a pagos trimestrales ISR</div></td><td></td></tr></tbody></table>
            <div class="sum"><div class="w"><span>TOTAL EN LETRAS:</span><span></span>
              <span class="l2">%s</span><span>Q TOTAL:</span></div><div class="q">%s</div></div>
            <div class="foot">
              <div><div><span class="k">Número de Autorización:</span>%s</div>
                <div><span class="k">Fecha de Certificación:</span>%s</div>
                <div>CERTIFICADOR:&nbsp; NINGUNO (DOCUMENTO DE PRUEBA)</div></div>
              <div>Control:&nbsp; %s</div>
              <div style="display:flex;gap:10px;align-items:center"><div class="qr">%s<span>PRUEBA</span></div>
                <div class="felmark">fel<small>Factura Electrónica</small></div></div>
            </div>
            <div class="legal">DOCUMENTO DE PRUEBA – SIN VALIDEZ FISCAL. No fue certificado ante la SAT ni por INFILE.</div>
            </div></body></html>""";
}
