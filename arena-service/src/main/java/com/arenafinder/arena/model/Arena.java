package com.arenafinder.arena.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "arenas")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Arena {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String address;

    @Column(nullable = false)
    private String city;

    @Column(nullable = false)
    private double latitude;

    @Column(nullable = false)
    private double longitude;

    @Column(nullable = false)
    private String openTime;

    @Column(nullable = false)
    private String closeTime;

    @Column(nullable = false)
    private double pricePerHour;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Sport sport;

    public enum Sport {
        FOOTBALL,
        BADMINTON,
        BOTH
    }

    /** Optional detail-page fields (Playo-style). Nullable so the
     *  original demo seeds — which have none of these — still load.
     *  phone: venue contact number as listed (e.g. "+919881066133").
     *  surface: e.g. "artificial turf". facilities: semicolon-
     *  separated list, e.g. "floodlights; parking; washroom".
     *  rating / reviewCount: Google Places average and review count
     *  (CHANGES.md §13 D) — only ever set from a real Places record
     *  (2 of 27 turfs have one); null means "no rating", never 0.
     *  photoUrl: relative path of a self-hosted photo under
     *  frontend/images/turfs/ (e.g. "images/turfs/forza-football.jpg"),
     *  set only when a real, visually verified venue photo exists;
     *  null means "no photos yet". Never a stock photo or a hotlink. */
    @Column(nullable = true)
    private String phone;

    @Column(nullable = true)
    private String surface;

    @Column(nullable = true, length = 500)
    private String facilities;

    @Column(nullable = true)
    private Double rating;

    @Column(nullable = true)
    private Integer reviewCount;

    @Column(nullable = true, length = 200)
    private String photoUrl;

    @Column(nullable = false)
    private Long ownerId;
}
