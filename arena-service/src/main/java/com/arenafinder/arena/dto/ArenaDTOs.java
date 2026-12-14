package com.arenafinder.arena.dto;

import java.io.Serializable;

import com.arenafinder.arena.model.Arena;
import com.fasterxml.jackson.annotation.JsonInclude;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

public class ArenaDTOs {

    /** Times are "HH:mm" (24-hour clock). */
    static final String TIME_PATTERN = "^([01]\\d|2[0-3]):[0-5]\\d$";

    @Data
    public static class CreateArenaRequest {
        @NotBlank(message = "Arena name is required")
        @Size(max = 100, message = "Arena name must be at most 100 characters")
        private String name;

        @NotBlank(message = "Address is required")
        @Size(max = 300, message = "Address must be at most 300 characters")
        private String address;

        @NotBlank(message = "Opening time is required")
        @Pattern(regexp = TIME_PATTERN, message = "Opening time must be HH:mm (24-hour)")
        private String openTime;

        @NotBlank(message = "Closing time is required")
        @Pattern(regexp = TIME_PATTERN, message = "Closing time must be HH:mm (24-hour)")
        private String closeTime;

        @NotBlank(message = "City is required")
        @Size(max = 80, message = "City must be at most 80 characters")
        private String city;

        @NotNull(message = "Longitude is required")
        @DecimalMin(value = "-180.0", message = "Longitude must be between -180 and 180")
        @DecimalMax(value = "180.0", message = "Longitude must be between -180 and 180")
        private Double longitude;

        @NotNull(message = "Latitude is required")
        @DecimalMin(value = "-90.0", message = "Latitude must be between -90 and 90")
        @DecimalMax(value = "90.0", message = "Latitude must be between -90 and 90")
        private Double latitude;

        @NotNull(message = "Price per hour is required")
        @Min(value = 1, message = "Price per hour must be at least 1")
        @DecimalMax(value = "100000.0", message = "Price per hour is unreasonably high")
        private Double pricePerHour;

        @NotNull(message = "Sport is required")
        private Arena.Sport sport;

        // Optional detail-page fields. Nullable — a venue without
        // them is still a valid listing.
        @Size(max = 20, message = "Phone must be at most 20 characters")
        private String phone;

        @Size(max = 100, message = "Surface must be at most 100 characters")
        private String surface;

        @Size(max = 500, message = "Facilities must be at most 500 characters")
        private String facilities;

        // Google Places rating (0–5) and review count — only from a
        // real Places record; null = no rating, never invented.
        @DecimalMin(value = "0.0", message = "Rating must be between 0 and 5")
        @DecimalMax(value = "5.0", message = "Rating must be between 0 and 5")
        private Double rating;

        @Min(value = 0, message = "Review count must be at least 0")
        private Integer reviewCount;

        // Self-hosted photo path, e.g. "images/turfs/forza-football.jpg".
        @Size(max = 200, message = "Photo URL must be at most 200 characters")
        @Pattern(regexp = "^(images/[A-Za-z0-9._/-]+|https://[^\\s]+)$", message = "Photo URL must be a local image path or https URL")
        private String photoUrl;
    }

    @Data
    public static class UpdateArenaRequest {
        @Size(max = 100, message = "Arena name must be at most 100 characters")
        private String name;

        @Size(max = 300, message = "Address must be at most 300 characters")
        private String address;

        @Size(max = 80, message = "City must be at most 80 characters")
        private String city;

        @DecimalMin(value = "-90.0", message = "Latitude must be between -90 and 90")
        @DecimalMax(value = "90.0", message = "Latitude must be between -90 and 90")
        private Double latitude;

        @DecimalMin(value = "-180.0", message = "Longitude must be between -180 and 180")
        @DecimalMax(value = "180.0", message = "Longitude must be between -180 and 180")
        private Double longitude;

        private Arena.Sport sport;

        @Pattern(regexp = TIME_PATTERN, message = "Opening time must be HH:mm (24-hour)")
        private String openTime;

        @Pattern(regexp = TIME_PATTERN, message = "Closing time must be HH:mm (24-hour)")
        private String closeTime;

        @Min(value = 1, message = "Price per hour must be at least 1")
        @DecimalMax(value = "100000.0", message = "Price per hour is unreasonably high")
        private Double pricePerHour;

        // Optional detail-page fields (null = leave unchanged).
        @Size(max = 20, message = "Phone must be at most 20 characters")
        private String phone;

        @Size(max = 100, message = "Surface must be at most 100 characters")
        private String surface;

        @Size(max = 500, message = "Facilities must be at most 500 characters")
        private String facilities;

        @DecimalMin(value = "0.0", message = "Rating must be between 0 and 5")
        @DecimalMax(value = "5.0", message = "Rating must be between 0 and 5")
        private Double rating;

        @Min(value = 0, message = "Review count must be at least 0")
        private Integer reviewCount;

        @Size(max = 200, message = "Photo URL must be at most 200 characters")
        @Pattern(regexp = "^(images/[A-Za-z0-9._/-]+|https://[^\\s]+)$", message = "Photo URL must be a local image path or https URL")
        private String photoUrl;
    }

    @Data
    public static class ArenaResponse implements Serializable {
        // Cached in Redis as JSON; Serializable keeps the DTO usable
        // with any Spring Cache provider.
        private static final long serialVersionUID = 1L;

        private Long id;

        /** Slice 3: who owns this arena. The frontend uses it to
         *  show owner controls; /arenas/mine filters by it. */
        private Long ownerId;

        private String name;

        @Size(max = 300, message = "Address must be at most 300 characters")
        private String address;

        @Size(max = 80, message = "City must be at most 80 characters")
        private String city;

        private Double longitude;

        private Double latitude;

        private Double pricePerHour;

        private String openTime;

        private String closeTime;

        private Arena.Sport sport;

        // Optional detail-page fields — null when unknown, never invented.
        private String phone;

        private String surface;

        private String facilities;

        // Google Places rating (0–5) and review count. Null when the
        // venue has no Places rating — the frontend shows nothing
        // then, never a 0 or a made-up score. photoUrl is the
        // relative path of a self-hosted venue photo
        // ("images/turfs/<slug>.jpg"); null = no photo yet.
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Double rating;

        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Integer reviewCount;

        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String photoUrl;

        // Distance from the user's location in km — set only by the
        // nearby search (GET /arenas/nearby). Null, and omitted from
        // the JSON entirely, for the plain /arenas list, whose
        // response is unchanged.
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Double distanceKm;
    }
}
