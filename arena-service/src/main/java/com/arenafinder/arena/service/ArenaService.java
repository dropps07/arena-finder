package com.arenafinder.arena.service;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import com.arenafinder.arena.config.CacheConfig;

import com.arenafinder.arena.dto.ArenaDTOs.ArenaResponse;
import com.arenafinder.arena.dto.ArenaDTOs.CreateArenaRequest;
import com.arenafinder.arena.dto.ArenaDTOs.UpdateArenaRequest;
import com.arenafinder.arena.exception.ArenaException.ArenaHasFutureBookingsException;
import com.arenafinder.arena.exception.ArenaException.ArenaNotFoundException;
import com.arenafinder.arena.exception.ArenaException.UnauthorizedArenaAccessException;
import com.arenafinder.arena.model.Arena;
import com.arenafinder.arena.repository.ArenaRepository;

import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
@RequiredArgsConstructor
public class ArenaService {
    private final ArenaRepository arenaRepository;
    private final BookingClient bookingClient;

    @Transactional
    @CacheEvict(value = CacheConfig.ARENAS_CACHE, allEntries = true)
    public ArenaResponse createArena(CreateArenaRequest request, Long ownerId, String role) {
        // Only arena owners may list arenas. The old code let any
        // authenticated user create one — the gateway only proves who
        // you are, not what you are allowed to do.
        if (!"ARENA_OWNER".equals(role)) {
            throw new UnauthorizedArenaAccessException();
        }
        validateCoordinates(request.getLatitude(), request.getLongitude());
        validateTimes(request.getOpenTime(), request.getCloseTime());
        log.info("Creating arena: {}", request.getName());
        Arena arena = Arena.builder()
                .name(request.getName())
                .address(request.getAddress())
                .city(request.getCity())
                .latitude(request.getLatitude())
                .longitude(request.getLongitude())
                .openTime(request.getOpenTime())
                .closeTime(request.getCloseTime())
                .pricePerHour(request.getPricePerHour())
                .sport(request.getSport())
                .phone(request.getPhone())
                .surface(request.getSurface())
                .facilities(request.getFacilities())
                .rating(request.getRating())
                .reviewCount(request.getReviewCount())
                .photoUrl(request.getPhotoUrl())
                .ownerId(ownerId)
                .build();
        arena = arenaRepository.save(arena);
        log.info("Arena created successfully with ID: {}", arena.getId());
        return mapToResponse(arena);
    }

    private ArenaResponse mapToResponse(Arena arena) {
        ArenaResponse response = new ArenaResponse();
        response.setId(arena.getId());
        response.setOwnerId(arena.getOwnerId());
        response.setName(arena.getName());
        response.setAddress(arena.getAddress());
        response.setCity(arena.getCity());
        response.setLatitude(arena.getLatitude());
        response.setLongitude(arena.getLongitude());
        response.setOpenTime(arena.getOpenTime());
        response.setCloseTime(arena.getCloseTime());
        response.setPricePerHour(arena.getPricePerHour());
        response.setSport(arena.getSport());
        response.setPhone(arena.getPhone());
        response.setSurface(arena.getSurface());
        response.setFacilities(arena.getFacilities());
        response.setRating(arena.getRating());
        response.setReviewCount(arena.getReviewCount());
        response.setPhotoUrl(arena.getPhotoUrl());
        return response;
    }

    // get one arena by id
    @Cacheable(value = CacheConfig.ARENAS_CACHE, key = "'id:' + #id")
    public ArenaResponse getArenaById(Long id) {
        Arena arena = arenaRepository.findById(id)
                .orElseThrow(() -> new ArenaNotFoundException(id));
        return mapToResponse(arena);
    }

    // get arenas by sport — a BOTH arena hosts every sport, so it
    // is included for any sport filter (FOOTBALL, BADMINTON, or
    // BOTH itself). The old exact findBySport never returned BOTH
    // arenas for a FOOTBALL or BADMINTON search; getArenasNearby
    // already included them, this path did not (CHANGES.md §13 B).
    @Cacheable(value = CacheConfig.ARENAS_CACHE, key = "'sport:' + #sport")
    public List<ArenaResponse> getArenasBySport(Arena.Sport sport) {
        return arenaRepository.findBySportIn(List.of(sport, Arena.Sport.BOTH)).stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    // Deliberately NOT cached: lat/lng/radius make near-unique keys
    // and each result carries a per-request distance. The list/search
    // endpoints above are the cacheable read path (see CacheConfig).
    public List<ArenaResponse> getArenasNearby(Double lat, Double lng,
            Double radiusKm, String sport) {
        validateCoordinates(lat, lng);
        if (radiusKm == null || radiusKm <= 0 || radiusKm > 500) {
            throw new IllegalArgumentException("radiusKm must be between 0 and 500");
        }
        // Haversine formula — finds arenas within radiusKm, nearest
        // first, with the distance on each result so the frontend can
        // show "2.3 km" on the card. The plain /arenas list never sets
        // distanceKm, so its response is unchanged.
        return arenaRepository.findAll().stream()
                .map(arena -> Map.entry(arena, calculateDistance(lat, lng,
                        arena.getLatitude(), arena.getLongitude())))
                .filter(entry -> entry.getValue() <= radiusKm)
                // An arena marked BOTH hosts every sport, so it matches
                // any sport filter. The old filter compared the sport
                // name exactly, so BOTH arenas never appeared in a
                // FOOTBALL or BADMINTON search.
                .filter(entry -> sport == null || "BOTH".equals(entry.getKey().getSport().name())
                        || entry.getKey().getSport().name().equalsIgnoreCase(sport))
                .sorted(Comparator.comparingDouble(Map.Entry::getValue))
                .map(entry -> {
                    ArenaResponse response = mapToResponse(entry.getKey());
                    response.setDistanceKm(Math.round(entry.getValue() * 10.0) / 10.0);
                    return response;
                })
                .collect(Collectors.toList());
    }

    /** Latitude -90..90, longitude -180..180. Out-of-range values are a 400, not a silent wrong result. */
    static void validateCoordinates(Double lat, Double lng) {
        if (lat == null || lat < -90 || lat > 90) {
            throw new IllegalArgumentException("latitude must be between -90 and 90");
        }
        if (lng == null || lng < -180 || lng > 180) {
            throw new IllegalArgumentException("longitude must be between -180 and 180");
        }
    }

    /** Times are "HH:mm"; opening must be before closing. */
    static void validateTimes(String openTime, String closeTime) {
        if (openTime == null || closeTime == null) {
            return;
        }
        try {
            java.time.LocalTime open = java.time.LocalTime.parse(openTime);
            java.time.LocalTime close = java.time.LocalTime.parse(closeTime);
            if (!close.isAfter(open)) {
                throw new IllegalArgumentException("closeTime must be after openTime");
            }
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("openTime and closeTime must be HH:mm (24-hour)");
        }
    }

    private double calculateDistance(double lat1, double lng1,
            double lat2, double lng2) {
        final int R = 6371; // Earth radius in km
        double latDistance = Math.toRadians(lat2 - lat1);
        double lngDistance = Math.toRadians(lng2 - lng1);
        double a = Math.sin(latDistance / 2) * Math.sin(latDistance / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                        * Math.sin(lngDistance / 2) * Math.sin(lngDistance / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return R * c;
    }

    // get arenas by city and sport — case-insensitive, so "lucknow",
    // "LUCKNOW" and "Lucknow" all match the stored "Lucknow".
    // A BOTH arena hosts every sport, so it is included for any
    // sport filter: the old findByCityAndSportIgnoreCase matched
    // the enum exactly, so BOTH arenas never appeared in a
    // city+FOOTBALL or city+BADMINTON search. Only getArenasNearby
    // handled BOTH before this (CHANGES.md §13 B). The city lookup
    // is done first and the sport is filtered in memory, so no new
    // repository query was needed.
    @Cacheable(value = CacheConfig.ARENAS_CACHE,
            key = "'city-sport:' + (#city == null ? '' : #city.trim().toLowerCase()) + ':' + #sport")
    public List<ArenaResponse> getArenasByCityAndSport(String city, Arena.Sport sport) {
        return arenaRepository.findByCityIgnoreCase(normaliseCity(city)).stream()
                .filter(a -> a.getSport() == sport || a.getSport() == Arena.Sport.BOTH)
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    // get all arenas
    @Cacheable(value = CacheConfig.ARENAS_CACHE, key = "'all'")
    public List<ArenaResponse> getAllArenas() {
        return arenaRepository.findAll().stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    // get by city — case-insensitive, leading/trailing whitespace trimmed,
    // so " lucknow " finds the Lucknow arenas too.
    @Cacheable(value = CacheConfig.ARENAS_CACHE,
            key = "'city:' + (#city == null ? '' : #city.trim().toLowerCase())")
    public List<ArenaResponse> getArenasByCity(String city) {
        return arenaRepository.findByCityIgnoreCase(normaliseCity(city)).stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    /** City params are trimmed before lookup; null stays null. */
    private static String normaliseCity(String city) {
        return city == null ? null : city.trim();
    }

    // update — only owner can update
    @Transactional
    @CacheEvict(value = CacheConfig.ARENAS_CACHE, allEntries = true)
    public ArenaResponse updateArena(Long id, UpdateArenaRequest request, Long ownerId) {
        Arena arena = arenaRepository.findById(id)
                .orElseThrow(() -> new ArenaNotFoundException(id));

        if (!arena.getOwnerId().equals(ownerId)) {
            throw new UnauthorizedArenaAccessException();
        }
        if (request.getLatitude() != null || request.getLongitude() != null) {
            validateCoordinates(
                    request.getLatitude() != null ? request.getLatitude() : arena.getLatitude(),
                    request.getLongitude() != null ? request.getLongitude() : arena.getLongitude());
        }
        if (request.getPricePerHour() != null && request.getPricePerHour() <= 0) {
            throw new IllegalArgumentException("pricePerHour must be greater than 0");
        }
        if (request.getOpenTime() != null || request.getCloseTime() != null) {
            validateTimes(
                    request.getOpenTime() != null ? request.getOpenTime() : arena.getOpenTime(),
                    request.getCloseTime() != null ? request.getCloseTime() : arena.getCloseTime());
        }
        if (request.getName() != null)
            arena.setName(request.getName());
        if (request.getAddress() != null)
            arena.setAddress(request.getAddress());
        if (request.getCity() != null)
            arena.setCity(request.getCity());
        if (request.getLatitude() != null)
            arena.setLatitude(request.getLatitude());
        if (request.getLongitude() != null)
            arena.setLongitude(request.getLongitude());
        if (request.getOpenTime() != null)
            arena.setOpenTime(request.getOpenTime());
        if (request.getCloseTime() != null)
            arena.setCloseTime(request.getCloseTime());
        if (request.getPricePerHour() != null)
            arena.setPricePerHour(request.getPricePerHour());
        if (request.getSport() != null)
            arena.setSport(request.getSport());
        if (request.getPhone() != null)
            arena.setPhone(request.getPhone());
        if (request.getSurface() != null)
            arena.setSurface(request.getSurface());
        if (request.getFacilities() != null)
            arena.setFacilities(request.getFacilities());
        if (request.getRating() != null)
            arena.setRating(request.getRating());
        if (request.getReviewCount() != null)
            arena.setReviewCount(request.getReviewCount());
        if (request.getPhotoUrl() != null)
            arena.setPhotoUrl(request.getPhotoUrl());
        arena = arenaRepository.save(arena); // ← was missing
        log.info("Arena updated successfully with ID: {}", arena.getId());
        return mapToResponse(arena);
    }

    /**
     * Slice 3: the caller's own arenas. Deliberately NOT cached —
     * it is per-owner and must reflect writes immediately; the
     * public search cache is evicted on every write anyway.
     */
    public List<ArenaResponse> getMyArenas(Long ownerId, String role) {
        if (!"ARENA_OWNER".equals(role)) {
            throw new UnauthorizedArenaAccessException();
        }
        return arenaRepository.findByOwnerId(ownerId).stream()
                .map(this::mapToResponse)
                .collect(Collectors.toList());
    }

    // delete — only owner can delete, and never with future
    // bookings (slice 3 guard: asks booking-service, fails closed
    // if it is unreachable). Cache eviction still fires on success;
    // a refused delete throws before eviction, so cached search
    // results stay correct.
    @Transactional
    @CacheEvict(value = CacheConfig.ARENAS_CACHE, allEntries = true)
    public void deleteArena(Long id, Long ownerId) {
        Arena arena = arenaRepository.findById(id)
                .orElseThrow(() -> new ArenaNotFoundException(id));
        if (!arena.getOwnerId().equals(ownerId)) {
            throw new UnauthorizedArenaAccessException();
        }
        long upcoming = bookingClient.upcomingBookingCount(id);
        if (upcoming > 0) {
            throw new ArenaHasFutureBookingsException(id, upcoming);
        }
        arenaRepository.delete(arena);
        log.info("Arena deleted successfully with ID: {}", arena.getId());
    }
}
