package com.fossiles.fossilescorebackend.application.service.store;

import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.CatalogColor;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.CatalogImage;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.CatalogProduct;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.CatalogResponse;
import com.fossiles.fossilescorebackend.application.util.KioscoInventoryInitRules;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductColorImageEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductWebEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductColorImageRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductWebRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Catálogo que publica la tienda en línea: productos con ficha web publicada, activos y con precio. */
@Service
@RequiredArgsConstructor
public class StoreCatalogService {

    /** Talla de lo que no se vende por talla. */
    public static final String SINGLE_SIZE = "UNICA";

    /** En la base el estado activo del producto aparece como 'A' y como 'ACTIVE'. */
    private static final Set<String> ACTIVE_STATUSES = Set.of("A", "ACTIVE", "ACTIVO");

    private final ProductWebRepository productWebRepository;
    private final ProductRepository productRepository;
    private final ProductColorImageRepository imageRepository;
    private final ColorRepository colorRepository;

    @Transactional(readOnly = true)
    public CatalogResponse getCatalog() {
        List<ProductWebEntity> webs = productWebRepository.findByPublishedTrue();
        Map<Long, ProductWebEntity> webByProduct = new HashMap<>();
        for (ProductWebEntity web : webs) {
            webByProduct.put(web.getProductId(), web);
        }

        // Todo en lote: productos, imágenes y colores (una consulta cada uno).
        List<ProductEntity> products = webByProduct.isEmpty()
                ? List.of()
                : productRepository.findAllById(webByProduct.keySet()).stream()
                        .filter(StoreCatalogService::isSellable)
                        .collect(Collectors.toList());
        Set<Long> productIds = products.stream().map(ProductEntity::getId).collect(Collectors.toSet());

        Map<Long, List<ProductColorImageEntity>> imagesByProduct = new HashMap<>();
        Map<Long, String> colorNames = new HashMap<>();
        if (!productIds.isEmpty()) {
            List<ProductColorImageEntity> images = imageRepository.findByProductIdInOrderBySortOrderAscIdAsc(productIds);
            for (ProductColorImageEntity image : images) {
                imagesByProduct.computeIfAbsent(image.getProductId(), k -> new ArrayList<>()).add(image);
            }
            Set<Long> colorIds = images.stream()
                    .map(ProductColorImageEntity::getColorId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            if (!colorIds.isEmpty()) {
                for (ColorEntity color : colorRepository.findAllById(colorIds)) {
                    colorNames.put(color.getId(), color.getName());
                }
            }
        }

        List<CatalogProduct> result = new ArrayList<>();
        for (ProductEntity product : products) {
            ProductWebEntity web = webByProduct.get(product.getId());
            result.add(toCatalogProduct(product, web,
                    imagesByProduct.getOrDefault(product.getId(), List.of()), colorNames));
        }
        result.sort(Comparator
                .comparing(CatalogProduct::getSortOrder)
                .thenComparing(p -> p.getName() == null ? "" : p.getName().toLowerCase(Locale.ROOT))
                .thenComparing(CatalogProduct::getId));

        return CatalogResponse.builder()
                .generatedAt(Instant.now().toString())
                .products(result)
                .build();
    }

    private static CatalogProduct toCatalogProduct(ProductEntity product, ProductWebEntity web,
                                                   List<ProductColorImageEntity> images,
                                                   Map<Long, String> colorNames) {
        List<CatalogImage> general = new ArrayList<>();
        // Las imágenes ya vienen por sort_order; el color aparece en el orden de su primera imagen.
        Map<Long, List<CatalogImage>> byColor = new LinkedHashMap<>();
        for (ProductColorImageEntity image : images) {
            CatalogImage dto = CatalogImage.builder().url(image.getUrl()).thumbUrl(image.getThumbUrl()).build();
            if (image.getColorId() == null) {
                general.add(dto);
            } else if (colorNames.containsKey(image.getColorId())) {
                byColor.computeIfAbsent(image.getColorId(), k -> new ArrayList<>()).add(dto);
            }
        }
        List<CatalogColor> colors = new ArrayList<>();
        for (Map.Entry<Long, List<CatalogImage>> entry : byColor.entrySet()) {
            colors.add(CatalogColor.builder()
                    .id(entry.getKey())
                    .name(colorNames.get(entry.getKey()))
                    .images(entry.getValue())
                    .build());
        }

        String webName = web.getWebName();
        return CatalogProduct.builder()
                .id(product.getId())
                .code(product.getCode())
                .name(webName != null && !webName.isBlank() ? webName : product.getName())
                .department(web.getDepartment())
                .section(web.getSection())
                .group(web.getWebGroup())
                .description(web.getDescription())
                .price(product.getSalePrice())
                .salePrice(discountedPrice(product))
                .sortOrder(web.getSortOrder() != null ? web.getSortOrder() : 0)
                .sizes(sizesOf(product))
                .images(general)
                .colors(colors)
                .build();
    }

    // ─── Reglas compartidas con los pedidos ─────────────────────────

    public static boolean isActive(ProductEntity product) {
        String status = product.getStatus();
        return status != null && ACTIVE_STATUSES.contains(status.trim().toUpperCase(Locale.ROOT));
    }

    /** Activo y con precio de venta: lo único que la tienda puede ofrecer. */
    public static boolean isSellable(ProductEntity product) {
        return isActive(product)
                && product.getSalePrice() != null
                && product.getSalePrice().compareTo(BigDecimal.ZERO) > 0;
    }

    /** Precio rebajado si es mayor que cero y menor que el normal; si no, null. */
    public static BigDecimal discountedPrice(ProductEntity product) {
        BigDecimal price = product.getSalePrice();
        BigDecimal discounted = product.getDiscountedPrice();
        if (price == null || discounted == null) {
            return null;
        }
        return discounted.compareTo(BigDecimal.ZERO) > 0 && discounted.compareTo(price) < 0 ? discounted : null;
    }

    /** Precio que paga hoy el cliente: el rebajado si aplica, si no el normal. */
    public static BigDecimal currentPrice(ProductEntity product) {
        BigDecimal discounted = discountedPrice(product);
        return discounted != null ? discounted : product.getSalePrice();
    }

    public static boolean usesSizes(ProductEntity product) {
        return KioscoInventoryInitRules.isCinchoProduct(product);
    }

    /** Cinchos: tallas de niño o de adulto (las mismas del inventario de kioscos). El resto: talla única. */
    public static List<String> sizesOf(ProductEntity product) {
        if (!usesSizes(product)) {
            return List.of(SINGLE_SIZE);
        }
        return KioscoInventoryInitRules.isKidsCinchoProduct(product)
                ? KioscoInventoryInitRules.KIDS_CINCHO_SIZES
                : KioscoInventoryInitRules.resolveCinchoSizes(product);
    }
}
