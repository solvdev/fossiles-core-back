package com.fossiles.fossilescorebackend.application.service.store;

import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.CatalogColor;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.CatalogImage;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.CatalogProduct;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.CatalogResponse;
import com.fossiles.fossilescorebackend.application.util.KioscoInventoryInitRules;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductWebEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductWebRepository;
import com.fossiles.fossilescorebackend.application.dto.store.StoreSiteDtos.SiteContent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    private final StorePhotoService photoService;
    private final StoreSiteService siteService;
    private final StorePromotionService promotionService;
    private final StoreCustomerService customerService;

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
        Map<Long, StorePhotoService.ProductPhotos> photos =
                photoService.load(products.stream().map(ProductEntity::getId).toList());

        Map<Long, List<com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.CatalogReview>> reviews =
                customerService.approvedByProduct();
        List<CatalogProduct> result = new ArrayList<>();
        for (ProductEntity product : products) {
            ProductWebEntity web = webByProduct.get(product.getId());
            CatalogProduct item = toCatalogProduct(product, web, photos.get(product.getId()));
            item.setReviews(reviews.getOrDefault(product.getId(), List.of()));
            result.add(item);
        }
        result.sort(Comparator
                .comparing(CatalogProduct::getSortOrder)
                .thenComparing(p -> p.getName() == null ? "" : p.getName().toLowerCase(Locale.ROOT))
                .thenComparing(CatalogProduct::getId));

        SiteContent site = siteService.publicContent();
        site.setPromotions(promotionService.currentPromotions());
        return CatalogResponse.builder()
                .generatedAt(Instant.now().toString())
                .products(result)
                .site(site)
                .build();
    }

    private static CatalogProduct toCatalogProduct(ProductEntity product, ProductWebEntity web,
                                                   StorePhotoService.ProductPhotos photos) {
        List<CatalogImage> general = images(photos.general());
        List<CatalogColor> colors = photos.visible(web).stream()
                .map(c -> CatalogColor.builder().id(c.id()).name(c.name()).images(images(c.urls())).build())
                .toList();

        String webName = web.getWebName();
        return CatalogProduct.builder()
                .id(product.getId())
                .code(product.getCode())
                .name(webName != null && !webName.isBlank() ? webName : product.getName())
                .department(web.getDepartment())
                .section(web.getSection())
                .group(web.getWebGroup())
                .description(web.getDescription())
                .price(com.fossiles.fossilescorebackend.application.util.OnlinePrice.up(product.getSalePrice()))
                .salePrice(storePrice(product, web))
                .sortOrder(web.getSortOrder() != null ? web.getSortOrder() : 0)
                .featured(Boolean.TRUE.equals(web.getFeatured()))
                .videoUrl(web.getVideoUrl())
                .measures(web.getMeasures())
                .sizes(sizesOf(product))
                .images(general)
                .colors(colors)
                .build();
    }

    private static List<CatalogImage> images(List<String> urls) {
        return urls.stream().map(url -> CatalogImage.builder().url(url).build()).toList();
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
        // La página cobra en quetzales enteros, hacia arriba.
        return discounted.compareTo(BigDecimal.ZERO) > 0 && discounted.compareTo(price) < 0
                ? com.fossiles.fossilescorebackend.application.util.OnlinePrice.up(discounted) : null;
    }

    /** Precio rebajado en la web: el descuento web del gestor si tiene, si no la rebaja de Productos. Null si no hay. */
    public static BigDecimal storePrice(ProductEntity product, ProductWebEntity web) {
        BigDecimal web_ = web == null ? null : StoreWebRules.webPrice(product.getSalePrice(), web.getDiscountPercent());
        return web_ != null ? web_ : discountedPrice(product);
    }

    /** Precio que paga hoy el cliente: el rebajado si aplica, si no el normal. */
    public static BigDecimal currentPrice(ProductEntity product) {
        BigDecimal discounted = discountedPrice(product);
        return discounted != null ? discounted : com.fossiles.fossilescorebackend.application.util.OnlinePrice.up(product.getSalePrice());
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
