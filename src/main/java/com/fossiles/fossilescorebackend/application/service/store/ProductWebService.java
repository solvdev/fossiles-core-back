package com.fossiles.fossilescorebackend.application.service.store;

import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ColorRow;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.DiscountRequest;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ProductWebRequest;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ProductWebRow;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.PublishRequest;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.PublishResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaAccessGuard;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaBotRuleService;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductWebEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductWebRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Gestor de la tienda en línea (Marketing > Tienda en línea): qué se publica, en qué sección y con qué colores.
 * Las fotos por color se manejan ahí mismo (WaProductPhotoService) y son las que manda el bot.
 */
@Service
@RequiredArgsConstructor
public class ProductWebService {

    /** Secciones de cada categoría (department): las mismas del menú de la tienda (fossiles-tienda/src/catalog/types.ts). */
    static final Map<String, Set<String>> SECTIONS = Map.of(
            "DAMAS", Set.of("billeteras", "bolsos", "cinchos", "cosmetiqueras", "monederos", "maletines", "accesorios"),
            "CABALLEROS", Set.of("cinchos", "billeteras", "portachequeras", "tarjeteros", "maletines", "accesorios"),
            "NINOS", Set.of("bolsos", "cinchos"));

    private final JdbcTemplate jdbc;
    private final ProductRepository productRepository;
    private final ProductWebRepository productWebRepository;
    private final StorePhotoService photos;
    private final WaBotRuleService rules;
    private final WaAccessGuard guard;

    /** Productos que se pueden vender en la web (sin los de Entrecueros ni de otras marcas) y los que ya tienen ficha o fotos. */
    @Transactional(readOnly = true)
    public List<ProductWebRow> list() throws BusinessException {
        guard.assertCanView();
        List<Map<String, Object>> found = jdbc.queryForList("SELECT p.id, COALESCE(c.name, '') AS category FROM product p "
                + "LEFT JOIN product_category c ON c.id = p.category_id "
                + "WHERE EXISTS (SELECT 1 FROM product_web w WHERE w.product_id = p.id) "
                + "OR EXISTS (SELECT 1 FROM wa_product_photo f WHERE f.product_id = p.id) OR (" + rules.compiled().active() + ") "
                + "ORDER BY p.name, p.code");
        Map<Long, String> categories = new HashMap<>();
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> row : found) {
            Long id = ((Number) row.get("id")).longValue();
            ids.add(id);
            categories.put(id, String.valueOf(row.get("category")));
        }
        return rows(ids, categories);
    }

    @Transactional(rollbackFor = Exception.class)
    public ProductWebRow save(Long productId, ProductWebRequest req) throws ResourceNotFoundException, BusinessException {
        guard.assertCanEdit();
        ProductEntity product = productRepository.findById(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product", productId));

        String department = upper(req.getDepartment());
        String section = blankToNull(req.getSection());
        section = section == null ? null : section.toLowerCase(Locale.ROOT);
        if (department != null && !SECTIONS.containsKey(department)) {
            throw new BusinessException("Categoría inválida.");
        }
        if (section != null && (department == null || !SECTIONS.get(department).contains(section))) {
            throw new BusinessException("Esa sección no existe en la categoría elegida.");
        }

        ProductWebEntity web = productWebRepository.findByProductId(productId)
                .orElseGet(() -> ProductWebEntity.builder().productId(productId).createdBy(guard.currentUserId()).build());
        web.setPublished(Boolean.TRUE.equals(req.getPublished()));
        web.setFeatured(Boolean.TRUE.equals(req.getFeatured()));
        web.setWebName(blankToNull(req.getWebName()));
        web.setDepartment(department);
        web.setSection(section);
        web.setWebGroup(blankToNull(req.getWebGroup()));
        web.setDescription(blankToNull(req.getDescription()));
        web.setSortOrder(req.getSortOrder() != null ? req.getSortOrder() : 0);
        web.setHiddenColors(StorePhotoService.joinHidden(req.getHiddenColors()));
        try {
            web.setVideoUrl(StoreWebRules.normalizeVideo(req.getVideoUrl()));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(e.getMessage());
        }
        web.setMeasures(blankToNull(req.getMeasures()));
        web.setDiscountPercent(percentOrNull(req.getDiscountPercent()));
        web.setUpdatedBy(guard.currentUserId());

        if (web.getPublished()) {
            List<String> missing = missing(product, web, photos.load(List.of(productId)).get(productId));
            if (!missing.isEmpty()) {
                throw new BusinessException("Para publicarlo falta " + String.join(", ", missing) + ".");
            }
        }
        productWebRepository.saveAndFlush(web);
        return rows(List.of(productId), Map.of()).get(0);
    }

    /** Publica o quita varios a la vez. Al publicar, los que no están completos se dejan como estaban y se dice por qué. */
    @Transactional(rollbackFor = Exception.class)
    public PublishResponse publish(PublishRequest req) throws BusinessException {
        guard.assertCanEdit();
        Map<Long, ProductWebEntity> webs = productWebRepository.findByProductIdIn(req.getProductIds()).stream()
                .collect(Collectors.toMap(ProductWebEntity::getProductId, w -> w));
        Map<Long, StorePhotoService.ProductPhotos> loaded = req.isPublished() ? photos.load(req.getProductIds()) : Map.of();
        List<String> skipped = new ArrayList<>();
        int changed = 0;
        for (ProductEntity product : productRepository.findAllById(req.getProductIds())) {
            ProductWebEntity web = webs.get(product.getId());
            if (req.isPublished()) {
                List<String> missing = missing(product, web, loaded.get(product.getId()));
                if (!missing.isEmpty()) {
                    skipped.add(product.getCode() + " " + product.getName() + ": falta " + String.join(", ", missing));
                    continue;
                }
            }
            if (web == null || Boolean.valueOf(req.isPublished()).equals(web.getPublished())) {
                continue;
            }
            web.setPublished(req.isPublished());
            web.setUpdatedBy(guard.currentUserId());
            productWebRepository.save(web);
            changed++;
        }
        return PublishResponse.builder().changed(changed).skipped(skipped).build();
    }

    /** Pone (o quita, con 0) el descuento web a todos, a una categoría, a una sección o a los elegidos. Devuelve cuántos cambió. */
    @Transactional(rollbackFor = Exception.class)
    public int discount(DiscountRequest req) throws BusinessException {
        guard.assertCanEdit();
        String scope = upper(req.getScope());
        String department = upper(req.getDepartment());
        String section = blankToNull(req.getSection());
        List<ProductWebEntity> targets;
        switch (scope == null ? "" : scope) {
            case "ALL" -> targets = productWebRepository.findByPublishedTrue();
            case "DEPARTMENT" -> {
                if (department == null || !SECTIONS.containsKey(department)) throw new BusinessException("Elige la categoría.");
                targets = productWebRepository.findAll().stream().filter(w -> department.equals(w.getDepartment())).toList();
            }
            case "SECTION" -> {
                if (department == null || section == null || !SECTIONS.getOrDefault(department, Set.of()).contains(section.toLowerCase(Locale.ROOT))) {
                    throw new BusinessException("Elige la categoría y la sección.");
                }
                String s = section.toLowerCase(Locale.ROOT);
                targets = productWebRepository.findAll().stream()
                        .filter(w -> department.equals(w.getDepartment()) && s.equals(w.getSection())).toList();
            }
            case "PRODUCTS" -> {
                if (req.getProductIds() == null || req.getProductIds().isEmpty()) throw new BusinessException("Elige al menos un producto.");
                targets = productWebRepository.findByProductIdIn(req.getProductIds());
            }
            default -> throw new BusinessException("Elige a qué productos aplicar el descuento.");
        }
        BigDecimal percent = percentOrNull(req.getPercent());
        int changed = 0;
        for (ProductWebEntity web : targets) {
            if (java.util.Objects.equals(web.getDiscountPercent() == null ? null : web.getDiscountPercent().stripTrailingZeros(),
                    percent == null ? null : percent.stripTrailingZeros())) {
                continue;
            }
            web.setDiscountPercent(percent);
            web.setUpdatedBy(guard.currentUserId());
            productWebRepository.save(web);
            changed++;
        }
        return changed;
    }

    // ─── Internos ───────────────────────────────────────────────────

    private List<ProductWebRow> rows(List<Long> ids, Map<Long, String> categories) {
        if (ids.isEmpty()) {
            return List.of();
        }
        Map<Long, ProductEntity> products = productRepository.findAllById(ids).stream()
                .collect(Collectors.toMap(ProductEntity::getId, p -> p));
        Map<Long, ProductWebEntity> webs = productWebRepository.findByProductIdIn(ids).stream()
                .collect(Collectors.toMap(ProductWebEntity::getProductId, w -> w));
        Map<Long, StorePhotoService.ProductPhotos> loaded = photos.load(ids);

        List<ProductWebRow> out = new ArrayList<>();
        for (Long id : ids) {
            ProductEntity product = products.get(id);
            if (product == null) {
                continue;
            }
            ProductWebEntity web = webs.get(id);
            StorePhotoService.ProductPhotos photo = loaded.get(id);
            Set<String> hidden = StorePhotoService.hidden(web);
            List<ColorRow> colors = photo.colors().stream().map(c -> ColorRow.builder()
                    .name(c.name()).cover(c.urls().get(0)).photos(c.urls().size())
                    .hidden(hidden.contains(c.key())).known(c.id() != null).build()).toList();
            String cover = colors.stream().filter(c -> !c.getHidden()).map(ColorRow::getCover).findFirst()
                    .orElse(photo.general().isEmpty() ? null : photo.general().get(0));
            out.add(ProductWebRow.builder()
                    .productId(id).code(product.getCode()).name(product.getName())
                    .category(categories.get(id))
                    .price(product.getSalePrice()).salePrice(StoreCatalogService.storePrice(product, web))
                    .cover(cover)
                    .published(web != null && Boolean.TRUE.equals(web.getPublished()))
                    .featured(web != null && Boolean.TRUE.equals(web.getFeatured()))
                    .webName(web == null ? null : web.getWebName())
                    .department(web == null ? null : web.getDepartment())
                    .section(web == null ? null : web.getSection())
                    .webGroup(web == null ? null : web.getWebGroup())
                    .description(web == null ? null : web.getDescription())
                    .sortOrder(web == null || web.getSortOrder() == null ? 0 : web.getSortOrder())
                    .videoUrl(web == null ? null : web.getVideoUrl())
                    .measures(web == null ? null : web.getMeasures())
                    .discountPercent(web == null ? null : web.getDiscountPercent())
                    .generalPhotos(photo.general().size()).referencePhoto(photo.reference()).colors(colors)
                    .missing(missing(product, web, photo)).build());
        }
        return out;
    }

    /** Lo indispensable para que la tienda lo pueda mostrar y cobrar. */
    private static List<String> missing(ProductEntity product, ProductWebEntity web, StorePhotoService.ProductPhotos photo) {
        List<String> out = new ArrayList<>();
        if (!StoreCatalogService.isActive(product)) {
            out.add("que esté activo en Productos");
        }
        if (product.getSalePrice() == null || product.getSalePrice().signum() <= 0) {
            out.add("el precio");
        }
        if (web == null || web.getDepartment() == null) {
            out.add("la categoría");
        }
        if (web == null || web.getSection() == null) {
            out.add("la sección");
        }
        if (photo == null || (photo.colors().isEmpty() && photo.general().isEmpty())) {
            out.add("una foto");
        } else if (!photo.colors().isEmpty() && photo.visible(web).isEmpty()) {
            out.add("un color visible");
        }
        return out;
    }

    private static BigDecimal percentOrNull(BigDecimal value) {
        return value == null || value.signum() <= 0 ? null : value.setScale(2, java.math.RoundingMode.HALF_UP);
    }

    private static String upper(String value) {
        String v = blankToNull(value);
        return v == null ? null : v.toUpperCase(Locale.ROOT);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
