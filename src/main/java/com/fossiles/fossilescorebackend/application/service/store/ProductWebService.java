package com.fossiles.fossilescorebackend.application.service.store;

import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ImageOrderItem;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ImageResponse;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ProductWebRequest;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ProductWebResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductColorImageEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductWebEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductColorImageRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductWebRepository;
import com.fossiles.fossilescorebackend.infrastructure.service.S3StorageService;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Ficha web de un producto y sus imágenes por color (lo que la tienda en línea publica). */
@Service
@RequiredArgsConstructor
public class ProductWebService {

    public static final Set<String> DEPARTMENTS = Set.of("DAMAS", "CABALLEROS", "NINOS");

    private static final Pattern SECTION_SLUG = Pattern.compile("[a-z0-9-]{1,40}");
    private static final int MAX_LEGACY_REF = 120;

    private final ProductRepository productRepository;
    private final ProductWebRepository productWebRepository;
    private final ProductColorImageRepository imageRepository;
    private final ColorRepository colorRepository;
    private final S3StorageService s3StorageService;
    private final SecurityUtil securityUtil;

    @Transactional(readOnly = true)
    public ProductWebResponse get(Long productId) throws ResourceNotFoundException {
        requireProduct(productId);
        ProductWebEntity web = productWebRepository.findByProductId(productId).orElse(null);
        return toResponse(productId, web);
    }

    @Transactional(rollbackFor = Exception.class)
    public ProductWebResponse upsert(Long productId, ProductWebRequest req)
            throws ResourceNotFoundException, BusinessException {
        requireProduct(productId);

        String department = blankToNull(req.getDepartment());
        if (department != null) {
            department = department.toUpperCase(Locale.ROOT);
            if (!DEPARTMENTS.contains(department)) {
                throw new BusinessException("Departamento inválido. Use DAMAS, CABALLEROS o NINOS.");
            }
        }
        String section = blankToNull(req.getSection());
        if (section != null) {
            section = section.toLowerCase(Locale.ROOT);
            if (!SECTION_SLUG.matcher(section).matches()) {
                throw new BusinessException(
                        "Sección inválida. Use solo minúsculas, números y guiones (máximo 40 caracteres).");
            }
        }

        Long userId = securityUtil.getCurrentUserId();
        ProductWebEntity web = productWebRepository.findByProductId(productId).orElse(null);
        if (web == null) {
            web = ProductWebEntity.builder().productId(productId).createdBy(userId).build();
        }
        web.setPublished(Boolean.TRUE.equals(req.getPublished()));
        web.setWebName(blankToNull(req.getWebName()));
        web.setDepartment(department);
        web.setSection(section);
        web.setWebGroup(blankToNull(req.getWebGroup()));
        web.setDescription(blankToNull(req.getDescription()));
        web.setSortOrder(req.getSortOrder() != null ? req.getSortOrder() : 0);
        web.setLegacyCode(blankToNull(req.getLegacyCode()));
        web.setUpdatedBy(userId);
        ProductWebEntity saved = productWebRepository.save(web);
        return toResponse(productId, saved);
    }

    /**
     * Sube una imagen del producto (general o de un color). Con {@code legacyRef}, si el producto ya tiene una
     * imagen con esa referencia se devuelve esa y no se sube nada: la carga desde la tienda vieja se puede repetir.
     *
     * <p>Sin transacción a propósito: la subida a S3 no debe mantener abierta una conexión a la base.
     */
    public ImageResponse addImage(Long productId, MultipartFile file, MultipartFile thumb, Long colorId,
                                  Integer sortOrder, String legacyRef)
            throws ResourceNotFoundException, BusinessException, IOException {
        requireProduct(productId);

        String ref = blankToNull(legacyRef);
        if (ref != null && ref.length() > MAX_LEGACY_REF) {
            throw new BusinessException("La referencia anterior admite hasta " + MAX_LEGACY_REF + " caracteres.");
        }
        if (sortOrder != null && sortOrder < 0) {
            throw new BusinessException("El orden no puede ser negativo.");
        }
        ColorEntity color = null;
        if (colorId != null) {
            color = colorRepository.findById(colorId)
                    .orElseThrow(() -> new BusinessException("El color indicado no existe."));
        }
        if (ref != null) {
            Optional<ProductColorImageEntity> existing = imageRepository.findFirstByProductIdAndLegacyRef(productId, ref);
            if (existing.isPresent()) {
                return toImageResponse(existing.get(), colorNames(List.of(existing.get())));
            }
        }

        requireImage(file, "El archivo");
        boolean hasThumb = thumb != null && !thumb.isEmpty();
        if (hasThumb) {
            requireImage(thumb, "La miniatura");
        }

        String url = s3StorageService.uploadImage(file).getUrl();
        String thumbUrl = hasThumb ? s3StorageService.uploadImage(thumb).getUrl() : null;

        ProductColorImageEntity entity = ProductColorImageEntity.builder()
                .productId(productId)
                .colorId(colorId)
                .url(url)
                .thumbUrl(thumbUrl)
                .sortOrder(sortOrder != null ? sortOrder : 0)
                .legacyRef(ref)
                .createdBy(securityUtil.getCurrentUserId())
                .build();
        try {
            ProductColorImageEntity saved = imageRepository.save(entity);
            Map<Long, String> names = new HashMap<>();
            if (color != null) {
                names.put(color.getId(), color.getName());
            }
            return toImageResponse(saved, names);
        } catch (DataIntegrityViolationException e) {
            // Dos cargas simultáneas de la misma referencia: gana la primera y se devuelve esa.
            if (ref != null) {
                Optional<ProductColorImageEntity> existing =
                        imageRepository.findFirstByProductIdAndLegacyRef(productId, ref);
                if (existing.isPresent()) {
                    return toImageResponse(existing.get(), colorNames(List.of(existing.get())));
                }
            }
            throw e;
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public List<ImageResponse> reorderImages(Long productId, List<ImageOrderItem> order)
            throws ResourceNotFoundException, BusinessException {
        requireProduct(productId);
        List<ProductColorImageEntity> images = imageRepository.findByProductIdOrderBySortOrderAscIdAsc(productId);
        Map<Long, ProductColorImageEntity> byId = images.stream()
                .collect(Collectors.toMap(ProductColorImageEntity::getId, i -> i));
        if (order != null) {
            for (ImageOrderItem item : order) {
                if (item == null || item.getId() == null || item.getSortOrder() == null || item.getSortOrder() < 0) {
                    throw new BusinessException("Cada imagen necesita su id y un orden mayor o igual a cero.");
                }
                ProductColorImageEntity image = byId.get(item.getId());
                if (image == null) {
                    throw new BusinessException("La imagen " + item.getId() + " no pertenece a este producto.");
                }
                image.setSortOrder(item.getSortOrder());
            }
            imageRepository.saveAll(images);
            imageRepository.flush();
        }
        return listImages(productId);
    }

    /** Borra la referencia a la imagen. El archivo queda en S3 (el servicio de almacenamiento no borra objetos). */
    @Transactional(rollbackFor = Exception.class)
    public void deleteImage(Long imageId) throws ResourceNotFoundException {
        ProductColorImageEntity image = imageRepository.findById(imageId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductColorImage", imageId));
        imageRepository.delete(image);
    }

    // ─── Internos ───────────────────────────────────────────────────

    private void requireProduct(Long productId) throws ResourceNotFoundException {
        if (productId == null || !productRepository.existsById(productId)) {
            throw new ResourceNotFoundException("Product", productId);
        }
    }

    private static void requireImage(MultipartFile file, String label) throws BusinessException {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(label + " está vacío.");
        }
        String contentType = file.getContentType();
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("image/")) {
            throw new BusinessException(label + " debe ser una imagen.");
        }
    }

    private ProductWebResponse toResponse(Long productId, ProductWebEntity web) {
        return ProductWebResponse.builder()
                .productId(productId)
                .published(web != null && Boolean.TRUE.equals(web.getPublished()))
                .webName(web != null ? web.getWebName() : null)
                .department(web != null ? web.getDepartment() : null)
                .section(web != null ? web.getSection() : null)
                .webGroup(web != null ? web.getWebGroup() : null)
                .description(web != null ? web.getDescription() : null)
                .sortOrder(web != null && web.getSortOrder() != null ? web.getSortOrder() : 0)
                .legacyCode(web != null ? web.getLegacyCode() : null)
                .images(listImages(productId))
                .build();
    }

    private List<ImageResponse> listImages(Long productId) {
        List<ProductColorImageEntity> images = imageRepository.findByProductIdOrderBySortOrderAscIdAsc(productId);
        Map<Long, String> names = colorNames(images);
        return images.stream().map(i -> toImageResponse(i, names)).collect(Collectors.toList());
    }

    private Map<Long, String> colorNames(List<ProductColorImageEntity> images) {
        Set<Long> ids = images.stream()
                .map(ProductColorImageEntity::getColorId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> names = new HashMap<>();
        if (!ids.isEmpty()) {
            for (ColorEntity color : colorRepository.findAllById(ids)) {
                names.put(color.getId(), color.getName());
            }
        }
        return names;
    }

    private static ImageResponse toImageResponse(ProductColorImageEntity image, Map<Long, String> colorNames) {
        return ImageResponse.builder()
                .id(image.getId())
                .colorId(image.getColorId())
                .colorName(image.getColorId() != null ? colorNames.get(image.getColorId()) : null)
                .url(image.getUrl())
                .thumbUrl(image.getThumbUrl())
                .sortOrder(image.getSortOrder())
                .legacyRef(image.getLegacyRef())
                .build();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
