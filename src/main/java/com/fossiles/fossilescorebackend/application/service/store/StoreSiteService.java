package com.fossiles.fossilescorebackend.application.service.store;

import com.fossiles.fossilescorebackend.application.dto.store.StoreSiteDtos.Location;
import com.fossiles.fossilescorebackend.application.dto.store.StoreSiteDtos.SectionImage;
import com.fossiles.fossilescorebackend.application.dto.store.StoreSiteDtos.SiteContent;
import com.fossiles.fossilescorebackend.application.dto.store.StoreSiteDtos.Slide;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaAccessGuard;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.StoreLocationEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.StoreSectionImageEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.StoreSettingEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.StoreSlideEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.StoreLocationRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.StoreSectionImageRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.StoreSettingRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.StoreSlideRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Gestor de la tienda en línea, lo que no es de un producto: carrusel de la portada, fotos de categorías y
 * secciones, tiendas físicas y ajustes (carrito encendido, envío, textos). Lo que hacía el administrador PHP viejo.
 */
@Service
@RequiredArgsConstructor
public class StoreSiteService {

    /** Ajustes que se pueden cambiar, con su regla. Los mismos nombres que usa la página (fossiles-tienda/src/config.ts). */
    static final Map<String, Predicate<String>> SETTINGS = new LinkedHashMap<>();

    static {
        SETTINGS.put("CART_ENABLED", v -> v.equals("true") || v.equals("false"));
        SETTINGS.put("CART_DISABLED_TEXT", v -> v.length() <= 200);
        SETTINGS.put("SHIPPING_COST", v -> v.matches("\\d{1,3}(\\.\\d{1,2})?") && new BigDecimal(v).compareTo(new BigDecimal("500")) <= 0);
        SETTINGS.put("ANNOUNCEMENT", v -> v.length() <= 160);
        SETTINGS.put("DELIVERY_TEXT", v -> v.length() <= 120);
        SETTINGS.put("RETURNS_TEXT", v -> v.length() <= 160);
        SETTINGS.put("WHATSAPP_NUMBER", v -> v.isEmpty() || v.matches("\\d{8,15}"));
        SETTINGS.put("COD_ENABLED", v -> v.equals("true") || v.equals("false"));
        SETTINGS.put("COD_SHIPPING_COST", v -> v.matches("\\d{1,3}(\\.\\d{1,2})?") && new BigDecimal(v).compareTo(new BigDecimal("500")) <= 0);
        SETTINGS.put("GA_ID", v -> v.isEmpty() || v.matches("G-[A-Z0-9]{6,14}"));
        SETTINGS.put("META_PIXEL_ID", v -> v.isEmpty() || v.matches("\\d{10,20}"));
        SETTINGS.put("GA_PROPERTY_ID", v -> v.isEmpty() || v.matches("\\d{6,15}"));
    }

    private static final Map<String, String> SETTING_ERRORS = Map.ofEntries(
            Map.entry("GA_ID", "El código de Google Analytics empieza con G- (por ejemplo G-AB12CD34EF)."),
            Map.entry("META_PIXEL_ID", "El píxel de Meta es solo el número (entre 10 y 20 dígitos)."),
            Map.entry("GA_PROPERTY_ID", "El ID de la propiedad de Analytics es solo el número (no el código que empieza con G-)."),
            Map.entry("COD_ENABLED", "El pago contra entrega debe estar encendido o apagado."),
            Map.entry("COD_SHIPPING_COST", "El envío contra entrega debe ser un monto entre 0 y 500."),
            Map.entry("CART_ENABLED", "El carrito debe estar encendido o apagado."),
            Map.entry("CART_DISABLED_TEXT", "El aviso de carrito apagado admite hasta 200 caracteres."),
            Map.entry("SHIPPING_COST", "El envío debe ser un monto entre 0 y 500."),
            Map.entry("ANNOUNCEMENT", "El anuncio admite hasta 160 caracteres."),
            Map.entry("DELIVERY_TEXT", "El texto de entrega admite hasta 120 caracteres."),
            Map.entry("RETURNS_TEXT", "El texto de garantía admite hasta 160 caracteres."),
            Map.entry("WHATSAPP_NUMBER", "El WhatsApp va solo con números, con código de país (502...)."));

    private final StoreSlideRepository slides;
    private final StoreSectionImageRepository sectionImages;
    private final StoreLocationRepository locations;
    private final StoreSettingRepository settings;
    private final WaAccessGuard guard;

    // ─── Lo que ve la página ────────────────────────────────────────

    @Transactional(readOnly = true)
    public SiteContent publicContent() {
        return SiteContent.builder()
                .slides(slides.findAllByOrderBySortOrderAscIdAsc().stream()
                        .filter(s -> Boolean.TRUE.equals(s.getActive())).map(StoreSiteService::toDto).toList())
                .sectionImages(sectionImages.findAllByOrderByDepartmentAscSectionAsc().stream().map(StoreSiteService::toDto).toList())
                .locations(locations.findAllByOrderBySortOrderAscNameAsc().stream()
                        .filter(l -> Boolean.TRUE.equals(l.getActive())).map(StoreSiteService::toDto).toList())
                .settings(currentSettings())
                .build();
    }

    // ─── Carrusel ───────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Slide> listSlides() throws BusinessException {
        guard.assertCanView();
        return slides.findAllByOrderBySortOrderAscIdAsc().stream().map(StoreSiteService::toDto).toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public Slide saveSlide(Long id, Slide req) throws BusinessException, ResourceNotFoundException {
        guard.assertCanEdit();
        StoreSlideEntity e = id == null
                ? StoreSlideEntity.builder().createdBy(guard.currentUserId()).build()
                : slides.findById(id).orElseThrow(() -> new ResourceNotFoundException("Slide", id));
        e.setImageUrl(image(req.getImageUrl(), true, "la foto"));
        e.setMobileImageUrl(image(req.getMobileImageUrl(), false, "la foto para celular"));
        e.setTitle(blankToNull(req.getTitle()));
        e.setSubtitle(blankToNull(req.getSubtitle()));
        e.setButtonText(blankToNull(req.getButtonText()));
        String link = blankToNull(req.getLinkUrl());
        if (link != null && !StoreWebRules.isLink(link)) {
            throw new BusinessException("El enlace debe ser una página de la tienda (/damas/bolsos) o empezar con https://.");
        }
        e.setLinkUrl(link);
        e.setSortOrder(req.getSortOrder() != null ? req.getSortOrder() : 0);
        e.setActive(req.getActive() == null || req.getActive());
        e.setUpdatedBy(guard.currentUserId());
        return toDto(slides.saveAndFlush(e));
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteSlide(Long id) throws BusinessException {
        guard.assertCanEdit();
        slides.deleteById(id);
    }

    // ─── Fotos de categorías y secciones ────────────────────────────

    @Transactional(readOnly = true)
    public List<SectionImage> listSectionImages() throws BusinessException {
        guard.assertCanView();
        return sectionImages.findAllByOrderByDepartmentAscSectionAsc().stream().map(StoreSiteService::toDto).toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public SectionImage saveSectionImage(SectionImage req) throws BusinessException {
        guard.assertCanEdit();
        String department = req.getDepartment().trim().toUpperCase(Locale.ROOT);
        String section = req.getSection() == null ? "" : req.getSection().trim().toLowerCase(Locale.ROOT);
        checkSection(department, section);
        StoreSectionImageEntity e = sectionImages.findByDepartmentAndSection(department, section)
                .orElseGet(() -> StoreSectionImageEntity.builder().department(department).section(section).build());
        e.setImageUrl(image(req.getImageUrl(), true, "la foto"));
        e.setUpdatedBy(guard.currentUserId());
        return toDto(sectionImages.saveAndFlush(e));
    }

    /** Quitar la foto deja la de siempre de la página. */
    @Transactional(rollbackFor = Exception.class)
    public void deleteSectionImage(String department, String section) throws BusinessException {
        guard.assertCanEdit();
        sectionImages.findByDepartmentAndSection(department.trim().toUpperCase(Locale.ROOT),
                section == null ? "" : section.trim().toLowerCase(Locale.ROOT)).ifPresent(sectionImages::delete);
    }

    // ─── Tiendas ────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Location> listLocations() throws BusinessException {
        guard.assertCanView();
        return locations.findAllByOrderBySortOrderAscNameAsc().stream().map(StoreSiteService::toDto).toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public Location saveLocation(Long id, Location req) throws BusinessException, ResourceNotFoundException {
        guard.assertCanEdit();
        StoreLocationEntity e = id == null
                ? StoreLocationEntity.builder().createdBy(guard.currentUserId()).build()
                : locations.findById(id).orElseThrow(() -> new ResourceNotFoundException("Tienda", id));
        e.setName(req.getName().trim());
        e.setAddress(blankToNull(req.getAddress()));
        e.setDepartment(blankToNull(req.getDepartment()));
        e.setPhone(blankToNull(req.getPhone()));
        String map = blankToNull(req.getMapUrl());
        if (map != null && !map.startsWith("https://")) {
            throw new BusinessException("El enlace del mapa debe empezar con https://.");
        }
        e.setMapUrl(map);
        e.setPhotoUrl(image(req.getPhotoUrl(), false, "la foto de la tienda"));
        e.setLogoUrl(image(req.getLogoUrl(), false, "el logo"));
        e.setHours(blankToNull(req.getHours()));
        e.setSortOrder(req.getSortOrder() != null ? req.getSortOrder() : 0);
        e.setActive(req.getActive() == null || req.getActive());
        e.setUpdatedBy(guard.currentUserId());
        return toDto(locations.saveAndFlush(e));
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteLocation(Long id) throws BusinessException {
        guard.assertCanEdit();
        locations.deleteById(id);
    }

    // ─── Ajustes ────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, String> getSettings() throws BusinessException {
        guard.assertCanView();
        return currentSettings();
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, String> saveSettings(Map<String, String> values) throws BusinessException {
        guard.assertCanEdit();
        if (values == null || values.isEmpty()) {
            throw new BusinessException("No hay ajustes para guardar.");
        }
        for (Map.Entry<String, String> entry : values.entrySet()) {
            Predicate<String> rule = SETTINGS.get(entry.getKey());
            if (rule == null) {
                throw new BusinessException("Ajuste desconocido: " + entry.getKey());
            }
            String value = entry.getValue() == null ? "" : entry.getValue().trim();
            if (!rule.test(value)) {
                throw new BusinessException(SETTING_ERRORS.get(entry.getKey()));
            }
            StoreSettingEntity e = settings.findById(entry.getKey())
                    .orElseGet(() -> StoreSettingEntity.builder().settingKey(entry.getKey()).build());
            e.setSettingValue(value);
            e.setUpdatedBy(guard.currentUserId());
            settings.save(e);
        }
        settings.flush();
        return currentSettings();
    }

    // ─── Internos ───────────────────────────────────────────────────

    private Map<String, String> currentSettings() {
        Map<String, String> out = new LinkedHashMap<>();
        for (StoreSettingEntity e : settings.findAll()) {
            if (SETTINGS.containsKey(e.getSettingKey())) {
                out.put(e.getSettingKey(), e.getSettingValue() == null ? "" : e.getSettingValue());
            }
        }
        return out;
    }

    static void checkSection(String department, String section) throws BusinessException {
        if (!ProductWebService.SECTIONS.containsKey(department)) {
            throw new BusinessException("Categoría inválida.");
        }
        if (!section.isEmpty() && !ProductWebService.SECTIONS.get(department).contains(section)) {
            throw new BusinessException("Esa sección no existe en la categoría elegida.");
        }
    }

    private static String image(String url, boolean required, String what) throws BusinessException {
        String v = blankToNull(url);
        if (v == null) {
            if (required) throw new BusinessException("Falta " + what + ".");
            return null;
        }
        if (!StoreWebRules.isImageUrl(v)) {
            throw new BusinessException("La dirección de " + what + " no es válida: súbela desde aquí.");
        }
        return v;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Slide toDto(StoreSlideEntity e) {
        return Slide.builder().id(e.getId()).title(e.getTitle()).subtitle(e.getSubtitle()).buttonText(e.getButtonText())
                .linkUrl(e.getLinkUrl()).imageUrl(e.getImageUrl()).mobileImageUrl(e.getMobileImageUrl())
                .sortOrder(e.getSortOrder()).active(e.getActive()).build();
    }

    private static SectionImage toDto(StoreSectionImageEntity e) {
        return SectionImage.builder().department(e.getDepartment()).section(e.getSection()).imageUrl(e.getImageUrl()).build();
    }

    private static Location toDto(StoreLocationEntity e) {
        return Location.builder().id(e.getId()).name(e.getName()).address(e.getAddress()).department(e.getDepartment())
                .phone(e.getPhone()).mapUrl(e.getMapUrl()).photoUrl(e.getPhotoUrl()).logoUrl(e.getLogoUrl())
                .hours(e.getHours()).sortOrder(e.getSortOrder()).active(e.getActive()).build();
    }
}
