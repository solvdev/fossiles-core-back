package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * «Menú con fotos» del chatbot: UNA imagen con los productos (o los colores de un producto) en cuadrícula, cada uno con
 * su foto, número, nombre y precio, como la carta de un restaurante. Va en un solo mensaje de WhatsApp con el texto del
 * bot como leyenda, en lugar de un texto + una lista sin fotos + varias fotos sueltas.
 * <p>
 * La imagen se arma aquí (Java2D) con las fotos públicas de los productos (S3) y se sube a Meta como media: no hace
 * falta una URL pública del back. La receta (spec) se guarda en el mensaje para volver a dibujarla en la bitácora.
 */
@Slf4j
@Service
public class WaMenuImageService {

    /** Máximo de cuadros en una imagen (4 columnas × 3 filas). */
    public static final int MAX_ITEMS = 12;

    public record MenuItem(String label, String price, String imageUrl) {
    }

    /** title: «Billeteras de caballero»; subtitle opcional; numbered: cuadros con número para que el cliente elija. */
    public record MenuSpec(String title, String subtitle, boolean numbered, List<MenuItem> items) {
    }

    private static final int WIDTH = 1080;
    private static final int PAD = 36;
    private static final int GAP = 22;
    private static final Color BG = new Color(0xF6F1EA);
    private static final Color INK = new Color(0x2E2219);
    private static final Color MUTED = new Color(0x7A6A5C);
    private static final Color ACCENT = new Color(0x9C6B3F);
    private static final Color CARD = Color.WHITE;
    private static final Color BORDER = new Color(0xE7DED3);
    private static final Color PLACEHOLDER = new Color(0xEFE7DC);

    private final ObjectMapper objectMapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    private final ExecutorService pool = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "wa-menu-photo");
        t.setDaemon(true);
        return t;
    });
    /** Fotos ya bajadas y reducidas (las de S3 pesan varios MB). Optional.empty() = no se pudo bajar. */
    private final Cache<String, Optional<BufferedImage>> photos = Caffeine.newBuilder()
            .maximumSize(300).expireAfterWrite(2, TimeUnit.HOURS).build();
    private final Cache<String, byte[]> rendered = Caffeine.newBuilder()
            .maximumSize(60).expireAfterWrite(1, TimeUnit.HOURS).build();

    public WaMenuImageService(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ receta

    public String toJson(MenuSpec spec) {
        try {
            return objectMapper.writeValueAsString(spec);
        } catch (Exception ex) {
            return null;
        }
    }

    public MenuSpec fromJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, MenuSpec.class);
        } catch (Exception ex) {
            return null;
        }
    }

    /** «1. Billetera Aldo (Q 355.00) · 2. …»: lo que la IA ve en el historial en lugar de la imagen. */
    public static String summary(MenuSpec spec) {
        return summary(spec, "imagen");
    }

    /** kind: «imagen» (menú con fotos) o «catálogo de WhatsApp». */
    public static String summary(MenuSpec spec, String kind) {
        List<String> parts = new ArrayList<>();
        int i = 1;
        for (MenuItem item : spec.items()) {
            String price = item.price() == null || item.price().isBlank() ? "" : " (" + item.price() + ")";
            parts.add((spec.numbered() ? (i++) + ". " : "") + item.label() + price);
        }
        return "(" + kind + " «" + spec.title() + "» con: " + String.join(" · ", parts) + ")";
    }

    // ------------------------------------------------------------------ dibujo

    /** JPEG de la receta. Lanza excepción si no se puede dibujar (p. ej. servidor sin fuentes): el que llama usa el respaldo. */
    public byte[] render(MenuSpec spec) throws Exception {
        String key = toJson(spec);
        byte[] cached = key == null ? null : rendered.getIfPresent(key);
        if (cached != null) {
            return cached;
        }
        List<MenuItem> items = spec.items().subList(0, Math.min(MAX_ITEMS, spec.items().size()));
        List<BufferedImage> images = loadPhotos(items);

        int n = items.size();
        int cols = n <= 1 ? 1 : n <= 4 ? 2 : n <= 9 ? 3 : 4;
        int rows = (n + cols - 1) / cols;
        int cellW = (WIDTH - 2 * PAD - (cols - 1) * GAP) / cols;
        int photoH = n == 1 ? Math.min(cellW, 760) : cellW;
        int labelSize = cols <= 2 ? 32 : cols == 3 ? 27 : 23;
        int priceSize = cols <= 2 ? 30 : cols == 3 ? 26 : 22;
        boolean anyPrice = items.stream().anyMatch(it -> it.price() != null && !it.price().isBlank());
        int textH = 22 + labelSize * 2 + 8 + (anyPrice ? priceSize + 20 : 0);
        int cellH = photoH + textH;
        boolean hasSubtitle = spec.subtitle() != null && !spec.subtitle().isBlank();
        int headerH = hasSubtitle ? 200 : 160;
        int footerH = spec.numbered() ? 96 : 40;
        int height = headerH + rows * cellH + (rows - 1) * GAP + footerH;

        BufferedImage canvas = new BufferedImage(WIDTH, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setColor(BG);
            g.fillRect(0, 0, WIDTH, height);

            // Encabezado: marca pequeña espaciada, título grande y subtítulo.
            g.setColor(ACCENT);
            g.setFont(font(Font.BOLD, 24));
            drawSpaced(g, "FOSSILES", PAD, 62, 6);
            g.setColor(INK);
            g.setFont(font(Font.BOLD, 52));
            g.drawString(ellipsize(g, display(spec.title()), WIDTH - 2 * PAD), PAD, 126);
            if (hasSubtitle) {
                g.setColor(MUTED);
                g.setFont(font(Font.PLAIN, 30));
                g.drawString(ellipsize(g, spec.subtitle(), WIDTH - 2 * PAD), PAD, 172);
            }

            for (int i = 0; i < n; i++) {
                int col = i % cols;
                int row = i / cols;
                int x = PAD + col * (cellW + GAP);
                int y = headerH + row * (cellH + GAP);
                int inRow = Math.min(cols, n - row * cols);
                if (inRow < cols) {
                    // Última fila incompleta: centrada.
                    x += (cols - inRow) * (cellW + GAP) / 2;
                }
                drawCell(g, items.get(i), images.get(i), spec.numbered() ? i + 1 : 0, x, y, cellW, photoH, cellH, labelSize, priceSize);
            }

            if (spec.numbered()) {
                g.setColor(MUTED);
                g.setFont(font(Font.PLAIN, 28));
                String hint = "Escríbenos el número o el nombre del que te guste";
                FontMetrics fm = g.getFontMetrics();
                g.drawString(hint, (WIDTH - fm.stringWidth(hint)) / 2, height - 40);
            }
        } finally {
            g.dispose();
        }
        byte[] jpeg = jpeg(canvas);
        if (key != null) {
            rendered.put(key, jpeg);
        }
        return jpeg;
    }

    private void drawCell(Graphics2D g, MenuItem item, BufferedImage photo, int number, int x, int y, int w, int photoH,
                          int h, int labelSize, int priceSize) {
        RoundRectangle2D card = new RoundRectangle2D.Float(x, y, w, h, 22, 22);
        g.setColor(CARD);
        g.fill(card);
        g.setColor(BORDER);
        g.setStroke(new BasicStroke(2f));
        g.draw(card);

        // Foto completa (sin recortar) centrada en un cuadro; sin foto, un recuadro con la inicial.
        int inset = 14;
        int boxW = w - 2 * inset;
        int boxH = photoH - inset;
        if (photo != null) {
            double scale = Math.min((double) boxW / photo.getWidth(), (double) boxH / photo.getHeight());
            int pw = (int) Math.round(photo.getWidth() * scale);
            int ph = (int) Math.round(photo.getHeight() * scale);
            g.drawImage(photo, x + inset + (boxW - pw) / 2, y + inset + (boxH - ph) / 2, pw, ph, null);
        } else {
            g.setColor(PLACEHOLDER);
            g.fill(new RoundRectangle2D.Float(x + inset, y + inset, boxW, boxH, 16, 16));
            g.setColor(ACCENT);
            g.setFont(font(Font.BOLD, Math.max(48, boxW / 4)));
            String initial = item.label() == null || item.label().isBlank() ? "?" : item.label().substring(0, 1).toUpperCase();
            FontMetrics fm = g.getFontMetrics();
            g.drawString(initial, x + inset + (boxW - fm.stringWidth(initial)) / 2,
                    y + inset + (boxH + fm.getAscent() - fm.getDescent()) / 2);
        }

        if (number > 0) {
            int d = labelSize + 22;
            g.setColor(ACCENT);
            g.fillOval(x + 12, y + 12, d, d);
            g.setColor(Color.WHITE);
            g.setFont(font(Font.BOLD, labelSize));
            FontMetrics fm = g.getFontMetrics();
            String s = String.valueOf(number);
            g.drawString(s, x + 12 + (d - fm.stringWidth(s)) / 2, y + 12 + (d + fm.getAscent() - fm.getDescent()) / 2);
        }

        int textX = x + 18;
        int textW = w - 36;
        int lineY = y + photoH + 14 + labelSize;
        g.setColor(INK);
        g.setFont(font(Font.BOLD, labelSize));
        for (String line : wrap(g, display(item.label()), textW, 2)) {
            g.drawString(line, textX, lineY);
            lineY += labelSize + 4;
        }
        if (item.price() != null && !item.price().isBlank()) {
            g.setColor(ACCENT);
            g.setFont(font(Font.BOLD, priceSize));
            g.drawString(ellipsize(g, item.price(), textW), textX, y + h - 20);
        }
    }

    private static final java.util.Set<String> SMALL_WORDS = java.util.Set.of("de", "del", "la", "el", "y", "con", "para", "en", "a");

    /** «Billetera cristian diseño» → «Billetera Cristian Diseño» (las palabras cortas quedan en minúscula). */
    static String display(String label) {
        if (label == null) {
            return "";
        }
        String[] words = label.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String w = words[i];
            if (w.isEmpty()) {
                continue;
            }
            boolean small = i > 0 && SMALL_WORDS.contains(w.toLowerCase(java.util.Locale.ROOT));
            sb.append(sb.isEmpty() ? "" : " ")
                    .append(small || !Character.isLowerCase(w.charAt(0)) ? w : Character.toUpperCase(w.charAt(0)) + w.substring(1));
        }
        return sb.toString();
    }

    private static Font font(int style, int size) {
        return new Font(Font.SANS_SERIF, style, size);
    }

    private static void drawSpaced(Graphics2D g, String text, int x, int y, int spacing) {
        FontMetrics fm = g.getFontMetrics();
        for (char c : text.toCharArray()) {
            g.drawString(String.valueOf(c), x, y);
            x += fm.charWidth(c) + spacing;
        }
    }

    private static String ellipsize(Graphics2D g, String text, int max) {
        String t = text == null ? "" : text;
        FontMetrics fm = g.getFontMetrics();
        if (fm.stringWidth(t) <= max) {
            return t;
        }
        while (!t.isEmpty() && fm.stringWidth(t + "…") > max) {
            t = t.substring(0, t.length() - 1);
        }
        return t.trim() + "…";
    }

    /** Parte el texto en hasta maxLines líneas que quepan en el ancho; la última lleva «…» si no cabe. */
    private static List<String> wrap(Graphics2D g, String text, int max, int maxLines) {
        List<String> lines = new ArrayList<>();
        FontMetrics fm = g.getFontMetrics();
        StringBuilder current = new StringBuilder();
        String[] words = (text == null ? "" : text.trim()).split("\\s+");
        for (int i = 0; i < words.length; i++) {
            String candidate = current.isEmpty() ? words[i] : current + " " + words[i];
            if (fm.stringWidth(candidate) <= max || current.isEmpty()) {
                current = new StringBuilder(candidate);
                continue;
            }
            lines.add(current.toString());
            current = new StringBuilder(words[i]);
            if (lines.size() == maxLines - 1) {
                StringBuilder rest = new StringBuilder(words[i]);
                for (int j = i + 1; j < words.length; j++) {
                    rest.append(' ').append(words[j]);
                }
                lines.add(ellipsize(g, rest.toString(), max));
                return lines;
            }
        }
        if (!current.isEmpty()) {
            lines.add(ellipsize(g, current.toString(), max));
        }
        return lines;
    }

    private static byte[] jpeg(BufferedImage image) throws Exception {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(0.88f);
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ fotos

    private List<BufferedImage> loadPhotos(List<MenuItem> items) {
        List<CompletableFuture<BufferedImage>> futures = new ArrayList<>();
        for (MenuItem item : items) {
            String url = item.imageUrl();
            futures.add(url == null ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.supplyAsync(() -> photos.get(url, this::download).orElse(null), pool));
        }
        List<BufferedImage> out = new ArrayList<>();
        for (CompletableFuture<BufferedImage> f : futures) {
            try {
                out.add(f.get(15, TimeUnit.SECONDS));
            } catch (Exception ex) {
                out.add(null);
            }
        }
        return out;
    }

    /** Baja una foto pública (http/https, nunca a la red interna) y la reduce a 600 px de lado. */
    private Optional<BufferedImage> download(String url) {
        try {
            URI uri = URI.create(url.trim().replace(" ", "%20"));
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
            if (!scheme.equals("https") && !scheme.equals("http") || uri.getHost() == null) {
                return Optional.empty();
            }
            for (InetAddress a : InetAddress.getAllByName(uri.getHost())) {
                if (a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress()) {
                    return Optional.empty();
                }
            }
            HttpResponse<byte[]> res = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() != 200 || res.body().length > 20_000_000) {
                return Optional.empty();
            }
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(res.body()));
            if (img == null) {
                return Optional.empty();
            }
            return Optional.of(shrink(img, 600));
        } catch (Exception ex) {
            log.debug("Menú WhatsApp: no se pudo bajar la foto {}: {}", url, ex.getMessage());
            return Optional.empty();
        }
    }

    private static BufferedImage shrink(BufferedImage img, int max) {
        double scale = Math.min(1.0, (double) max / Math.max(img.getWidth(), img.getHeight()));
        int w = Math.max(1, (int) Math.round(img.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(img.getHeight() * scale));
        // Fondo blanco: las fotos PNG con transparencia quedarían negras en JPEG.
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.drawImage(img, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return out;
    }
}
