package dev.quarkos.cosmetics.gallery.store;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record CosmeticSummary(
        String id,
        String name,
        String description,
        String slot,
        String authorUuid,
        String authorName,
        int elements,
        int triangles,
        String status,
        String takedownBy,
        String createdAt
) {
    public static CosmeticSummary from(StoredCosmetic cosmetic) {
        return new CosmeticSummary(
                cosmetic.id(),
                cosmetic.name(),
                cosmetic.description(),
                cosmetic.slot(),
                cosmetic.authorUuid(),
                cosmetic.authorName(),
                cosmetic.elements(),
                cosmetic.triangles(),
                cosmetic.status(),
                cosmetic.takedownBy(),
                cosmetic.createdAt()
        );
    }
}
