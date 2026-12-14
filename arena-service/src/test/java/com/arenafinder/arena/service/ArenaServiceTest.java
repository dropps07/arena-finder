package com.arenafinder.arena.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.arenafinder.arena.dto.ArenaDTOs.ArenaResponse;
import com.arenafinder.arena.dto.ArenaDTOs.CreateArenaRequest;
import com.arenafinder.arena.dto.ArenaDTOs.UpdateArenaRequest;
import com.arenafinder.arena.exception.ArenaException.ArenaNotFoundException;
import com.arenafinder.arena.exception.ArenaException.UnauthorizedArenaAccessException;
import com.arenafinder.arena.model.Arena;
import com.arenafinder.arena.repository.ArenaRepository;

/**
 * Unit tests for ArenaService — repository is mocked, no database.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ArenaService Unit Tests")
class ArenaServiceTest {

    @Mock
    private ArenaRepository arenaRepository;

    @Mock
    private BookingClient bookingClient;

    @InjectMocks
    private ArenaService arenaService;

    private Arena arena(Long id, Arena.Sport sport, String city) {
        return arenaAt(id, sport, city, 25.3176, 82.9739);
    }

    private Arena arenaAt(Long id, Arena.Sport sport, String city, double lat, double lng) {
        return Arena.builder()
                .id(id)
                .name("Arena " + id)
                .address("Somewhere")
                .city(city)
                .latitude(lat)
                .longitude(lng)
                .openTime("06:00")
                .closeTime("22:00")
                .pricePerHour(500.0)
                .sport(sport)
                .ownerId(10L)
                .build();
    }

    private CreateArenaRequest validRequest() {
        CreateArenaRequest request = new CreateArenaRequest();
        request.setName("New Turf");
        request.setAddress("MG Road");
        request.setCity("Varanasi");
        request.setLatitude(25.3176);
        request.setLongitude(82.9739);
        request.setOpenTime("06:00");
        request.setCloseTime("22:00");
        request.setPricePerHour(500.0);
        request.setSport(Arena.Sport.FOOTBALL);
        return request;
    }

    @Test
    @DisplayName("An ARENA_OWNER can create an arena")
    void createArena_asOwner_succeeds() {
        when(arenaRepository.save(any(Arena.class))).thenAnswer(inv -> {
            Arena saved = inv.getArgument(0);
            saved.setId(1L);
            return saved;
        });

        ArenaResponse response = arenaService.createArena(validRequest(), 10L, "ARENA_OWNER");

        assertThat(response.getId()).isEqualTo(1L);
        assertThat(response.getName()).isEqualTo("New Turf");
    }

    @Test
    @DisplayName("Create stores the optional detail fields (phone, surface, facilities)")
    void createArena_withDetailFields_returnsThem() {
        CreateArenaRequest request = validRequest();
        request.setPhone("+919881066133");
        request.setSurface("artificial turf");
        request.setFacilities("floodlights; parking; washroom");
        when(arenaRepository.save(any(Arena.class))).thenAnswer(inv -> {
            Arena saved = inv.getArgument(0);
            saved.setId(1L);
            return saved;
        });

        ArenaResponse response = arenaService.createArena(request, 10L, "ARENA_OWNER");

        assertThat(response.getPhone()).isEqualTo("+919881066133");
        assertThat(response.getSurface()).isEqualTo("artificial turf");
        assertThat(response.getFacilities()).isEqualTo("floodlights; parking; washroom");
    }

    @Test
    @DisplayName("Create without detail fields leaves them null (demo seeds still work)")
    void createArena_withoutDetailFields_nulls() {
        when(arenaRepository.save(any(Arena.class))).thenAnswer(inv -> {
            Arena saved = inv.getArgument(0);
            saved.setId(1L);
            return saved;
        });

        ArenaResponse response = arenaService.createArena(validRequest(), 10L, "ARENA_OWNER");

        assertThat(response.getPhone()).isNull();
        assertThat(response.getSurface()).isNull();
        assertThat(response.getFacilities()).isNull();
    }

    @Test
    @DisplayName("Owner can update phone, surface and facilities")
    void updateArena_owner_setsDetailFields() {
        when(arenaRepository.findById(1L)).thenReturn(Optional.of(arena(1L, Arena.Sport.FOOTBALL, "Varanasi")));
        when(arenaRepository.save(any(Arena.class))).thenAnswer(inv -> inv.getArgument(0));
        UpdateArenaRequest request = new UpdateArenaRequest();
        request.setPhone("+919881066133");
        request.setSurface("artificial turf");
        request.setFacilities("floodlights; parking");

        ArenaResponse response = arenaService.updateArena(1L, request, 10L);

        assertThat(response.getPhone()).isEqualTo("+919881066133");
        assertThat(response.getSurface()).isEqualTo("artificial turf");
        assertThat(response.getFacilities()).isEqualTo("floodlights; parking");
    }

    @Test
    @DisplayName("Create stores the rating, review count and photo URL (§13 D)")
    void createArena_withRatingAndPhoto_returnsThem() {
        CreateArenaRequest request = validRequest();
        request.setRating(4.85);
        request.setReviewCount(67);
        request.setPhotoUrl("images/turfs/forza-football.jpg");
        when(arenaRepository.save(any(Arena.class))).thenAnswer(inv -> {
            Arena saved = inv.getArgument(0);
            saved.setId(1L);
            return saved;
        });

        ArenaResponse response = arenaService.createArena(request, 10L, "ARENA_OWNER");

        assertThat(response.getRating()).isEqualTo(4.85);
        assertThat(response.getReviewCount()).isEqualTo(67);
        assertThat(response.getPhotoUrl()).isEqualTo("images/turfs/forza-football.jpg");
    }

    @Test
    @DisplayName("Create without rating/photo leaves them null — no invented rating or photo")
    void createArena_withoutRatingAndPhoto_nulls() {
        when(arenaRepository.save(any(Arena.class))).thenAnswer(inv -> {
            Arena saved = inv.getArgument(0);
            saved.setId(1L);
            return saved;
        });

        ArenaResponse response = arenaService.createArena(validRequest(), 10L, "ARENA_OWNER");

        assertThat(response.getRating()).isNull();
        assertThat(response.getReviewCount()).isNull();
        assertThat(response.getPhotoUrl()).isNull();
    }

    @Test
    @DisplayName("Owner can update rating, review count and photo URL")
    void updateArena_owner_setsRatingAndPhoto() {
        when(arenaRepository.findById(1L)).thenReturn(Optional.of(arena(1L, Arena.Sport.FOOTBALL, "Varanasi")));
        when(arenaRepository.save(any(Arena.class))).thenAnswer(inv -> inv.getArgument(0));
        UpdateArenaRequest request = new UpdateArenaRequest();
        request.setRating(4.71);
        request.setReviewCount(78);
        request.setPhotoUrl("images/turfs/force-playing-fields.jpg");

        ArenaResponse response = arenaService.updateArena(1L, request, 10L);

        assertThat(response.getRating()).isEqualTo(4.71);
        assertThat(response.getReviewCount()).isEqualTo(78);
        assertThat(response.getPhotoUrl()).isEqualTo("images/turfs/force-playing-fields.jpg");
    }

    @Test
    @DisplayName("List maps rating/photo when present and null when absent (§13 D)")
    void getAllArenas_mapsRatingAndPhoto() {
        Arena withRating = arena(1L, Arena.Sport.FOOTBALL, "Pune");
        withRating.setRating(4.85);
        withRating.setReviewCount(67);
        withRating.setPhotoUrl("images/turfs/forza-football.jpg");
        Arena withoutRating = arena(2L, Arena.Sport.FOOTBALL, "Pune");
        when(arenaRepository.findAll()).thenReturn(List.of(withRating, withoutRating));

        List<ArenaResponse> found = arenaService.getAllArenas();

        assertThat(found.get(0).getRating()).isEqualTo(4.85);
        assertThat(found.get(0).getReviewCount()).isEqualTo(67);
        assertThat(found.get(0).getPhotoUrl()).isEqualTo("images/turfs/forza-football.jpg");
        assertThat(found.get(1).getRating()).isNull();
        assertThat(found.get(1).getReviewCount()).isNull();
        assertThat(found.get(1).getPhotoUrl()).isNull();
    }

    @Test
    @DisplayName("A PLAYER cannot create an arena (403)")
    void createArena_asPlayer_throws() {
        assertThatThrownBy(() -> arenaService.createArena(validRequest(), 10L, "PLAYER"))
                .isInstanceOf(UnauthorizedArenaAccessException.class);
        verify(arenaRepository, never()).save(any());
    }

    @Test
    @DisplayName("Create rejects a latitude outside -90..90")
    void createArena_invalidLatitude_throws() {
        CreateArenaRequest request = validRequest();
        request.setLatitude(200.0);

        assertThatThrownBy(() -> arenaService.createArena(request, 10L, "ARENA_OWNER"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("latitude must be between -90 and 90");
    }

    @Test
    @DisplayName("Create rejects closing before opening")
    void createArena_closeBeforeOpen_throws() {
        CreateArenaRequest request = validRequest();
        request.setCloseTime("05:00");

        assertThatThrownBy(() -> arenaService.createArena(request, 10L, "ARENA_OWNER"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("close");
    }

    @Test
    @DisplayName("Get by unknown id throws 404")
    void getArenaById_unknown_throws() {
        when(arenaRepository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> arenaService.getArenaById(99L))
                .isInstanceOf(ArenaNotFoundException.class);
    }

    @Test
    @DisplayName("City search is case-insensitive: lucknow, LUCKNOW and Lucknow all match")
    void getArenasByCity_caseInsensitive() {
        // The old findByCity was case-sensitive, so typing "lucknow"
        // in the search box returned nothing.
        List<Arena> lucknow = List.of(
                arena(1L, Arena.Sport.FOOTBALL, "Lucknow"),
                arena(2L, Arena.Sport.FOOTBALL, "Lucknow"));
        when(arenaRepository.findByCityIgnoreCase(anyString())).thenReturn(lucknow);

        assertThat(arenaService.getArenasByCity("lucknow")).hasSize(2);
        assertThat(arenaService.getArenasByCity("LUCKNOW")).hasSize(2);
        assertThat(arenaService.getArenasByCity("Lucknow")).hasSize(2);
        verify(arenaRepository).findByCityIgnoreCase("lucknow");
        verify(arenaRepository).findByCityIgnoreCase("LUCKNOW");
        verify(arenaRepository).findByCityIgnoreCase("Lucknow");
    }

    @Test
    @DisplayName("City search trims surrounding whitespace")
    void getArenasByCity_trimsWhitespace() {
        when(arenaRepository.findByCityIgnoreCase(anyString())).thenReturn(List.of());

        arenaService.getArenasByCity("  Lucknow  ");

        verify(arenaRepository).findByCityIgnoreCase("Lucknow");
    }

    @Test
    @DisplayName("City + sport search is case-insensitive too")
    void getArenasByCityAndSport_caseInsensitive() {
        // The city lookup is case-insensitive; the sport filter then
        // keeps the requested sport plus BOTH arenas (§13 B).
        when(arenaRepository.findByCityIgnoreCase(anyString()))
                .thenReturn(List.of(arena(1L, Arena.Sport.FOOTBALL, "Lucknow")));

        List<ArenaResponse> found =
                arenaService.getArenasByCityAndSport("lucknow", Arena.Sport.FOOTBALL);

        assertThat(found).hasSize(1);
        verify(arenaRepository).findByCityIgnoreCase("lucknow");
    }

    @Test
    @DisplayName("City + FOOTBALL search includes BOTH arenas, excludes BADMINTON-only ones")
    void getArenasByCityAndSport_football_includesBoth() {
        when(arenaRepository.findByCityIgnoreCase(anyString())).thenReturn(List.of(
                arena(1L, Arena.Sport.FOOTBALL, "Lucknow"),
                arena(2L, Arena.Sport.BOTH, "Lucknow"),
                arena(3L, Arena.Sport.BADMINTON, "Lucknow")));

        List<ArenaResponse> found =
                arenaService.getArenasByCityAndSport("Lucknow", Arena.Sport.FOOTBALL);

        assertThat(found).extracting(ArenaResponse::getId).containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    @DisplayName("City + BADMINTON search includes BOTH arenas, excludes FOOTBALL-only ones")
    void getArenasByCityAndSport_badminton_includesBoth() {
        when(arenaRepository.findByCityIgnoreCase(anyString())).thenReturn(List.of(
                arena(1L, Arena.Sport.FOOTBALL, "Lucknow"),
                arena(2L, Arena.Sport.BOTH, "Lucknow"),
                arena(3L, Arena.Sport.BADMINTON, "Lucknow")));

        List<ArenaResponse> found =
                arenaService.getArenasByCityAndSport("Lucknow", Arena.Sport.BADMINTON);

        assertThat(found).extracting(ArenaResponse::getId).containsExactlyInAnyOrder(2L, 3L);
    }

    @Test
    @DisplayName("Sport-only FOOTBALL search includes BOTH arenas")
    void getArenasBySport_football_includesBoth() {
        when(arenaRepository.findBySportIn(List.of(Arena.Sport.FOOTBALL, Arena.Sport.BOTH)))
                .thenReturn(List.of(
                        arena(1L, Arena.Sport.FOOTBALL, "Lucknow"),
                        arena(2L, Arena.Sport.BOTH, "Lucknow")));

        List<ArenaResponse> found = arenaService.getArenasBySport(Arena.Sport.FOOTBALL);

        assertThat(found).extracting(ArenaResponse::getId).containsExactlyInAnyOrder(1L, 2L);
        verify(arenaRepository).findBySportIn(List.of(Arena.Sport.FOOTBALL, Arena.Sport.BOTH));
    }

    @Test
    @DisplayName("Sport-only BADMINTON search includes BOTH arenas")
    void getArenasBySport_badminton_includesBoth() {
        when(arenaRepository.findBySportIn(List.of(Arena.Sport.BADMINTON, Arena.Sport.BOTH)))
                .thenReturn(List.of(
                        arena(2L, Arena.Sport.BOTH, "Lucknow"),
                        arena(3L, Arena.Sport.BADMINTON, "Lucknow")));

        List<ArenaResponse> found = arenaService.getArenasBySport(Arena.Sport.BADMINTON);

        assertThat(found).extracting(ArenaResponse::getId).containsExactlyInAnyOrder(2L, 3L);
        verify(arenaRepository).findBySportIn(List.of(Arena.Sport.BADMINTON, Arena.Sport.BOTH));
    }

    @Test
    @DisplayName("Sport-only BOTH search returns only BOTH arenas")
    void getArenasBySport_both_returnsOnlyBoth() {
        when(arenaRepository.findBySportIn(List.of(Arena.Sport.BOTH, Arena.Sport.BOTH)))
                .thenReturn(List.of(arena(2L, Arena.Sport.BOTH, "Lucknow")));

        List<ArenaResponse> found = arenaService.getArenasBySport(Arena.Sport.BOTH);

        assertThat(found).extracting(ArenaResponse::getId).containsExactly(2L);
    }

    @Test
    @DisplayName("Nearby search returns arenas nearest-first with distanceKm set")
    void getArenasNearby_ordersNearestFirst_andSetsDistanceKm() {
        // ~0 km, ~5.6 km and ~16.7 km from the search point, listed far-first
        // on purpose — the service must sort them nearest-first.
        when(arenaRepository.findAll()).thenReturn(List.of(
                arenaAt(3L, Arena.Sport.FOOTBALL, "Lucknow", 27.0000, 80.9500),
                arenaAt(1L, Arena.Sport.FOOTBALL, "Lucknow", 26.8500, 80.9500),
                arenaAt(2L, Arena.Sport.FOOTBALL, "Lucknow", 26.9000, 80.9500)));

        List<ArenaResponse> found =
                arenaService.getArenasNearby(26.8500, 80.9500, 20.0, null);

        assertThat(found).extracting(ArenaResponse::getId).containsExactly(1L, 2L, 3L);
        assertThat(found.get(0).getDistanceKm()).isEqualTo(0.0);
        assertThat(found.get(1).getDistanceKm()).isGreaterThan(0.0).isLessThan(10.0);
        assertThat(found.get(2).getDistanceKm()).isGreaterThan(10.0).isLessThan(20.0);
    }

    @Test
    @DisplayName("Plain arena list leaves distanceKm null (response unchanged)")
    void getAllArenas_distanceKmIsNull() {
        when(arenaRepository.findAll()).thenReturn(
                List.of(arena(1L, Arena.Sport.FOOTBALL, "Lucknow")));

        List<ArenaResponse> found = arenaService.getAllArenas();

        assertThat(found).hasSize(1);
        assertThat(found.get(0).getDistanceKm()).isNull();
    }

    @Test
    @DisplayName("Nearby search with a sport also returns BOTH-sport arenas")
    void getArenasNearby_includesBothSport() {
        // The old code filtered by exact sport match, so a BOTH arena
        // never appeared in a FOOTBALL or BADMINTON search.
        when(arenaRepository.findAll()).thenReturn(List.of(
                arena(1L, Arena.Sport.FOOTBALL, "Varanasi"),
                arena(2L, Arena.Sport.BOTH, "Varanasi"),
                arena(3L, Arena.Sport.BADMINTON, "Varanasi")));

        List<ArenaResponse> found =
                arenaService.getArenasNearby(25.3176, 82.9739, 10.0, "FOOTBALL");

        assertThat(found).extracting(ArenaResponse::getId).containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    @DisplayName("Nearby search rejects a negative radius")
    void getArenasNearby_negativeRadius_throws() {
        assertThatThrownBy(() ->
                arenaService.getArenasNearby(25.3176, 82.9739, -1.0, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("A non-owner cannot update an arena")
    void updateArena_nonOwner_throws() {
        when(arenaRepository.findById(1L)).thenReturn(Optional.of(arena(1L, Arena.Sport.FOOTBALL, "Varanasi")));

        assertThatThrownBy(() -> arenaService.updateArena(1L, new UpdateArenaRequest(), 99L))
                .isInstanceOf(UnauthorizedArenaAccessException.class);
        verify(arenaRepository, never()).save(any());
    }

    @Test
    @DisplayName("Owner can delete their arena")
    void deleteArena_owner_succeeds() {
        when(arenaRepository.findById(1L)).thenReturn(Optional.of(arena(1L, Arena.Sport.FOOTBALL, "Varanasi")));

        arenaService.deleteArena(1L, 10L);

        verify(arenaRepository).delete(any(Arena.class));
    }

    @Test
    @DisplayName("A non-owner cannot delete an arena")
    void deleteArena_nonOwner_throws() {
        when(arenaRepository.findById(1L)).thenReturn(Optional.of(arena(1L, Arena.Sport.FOOTBALL, "Varanasi")));

        assertThatThrownBy(() -> arenaService.deleteArena(1L, 99L))
                .isInstanceOf(UnauthorizedArenaAccessException.class);
        verify(arenaRepository, never()).delete(any(Arena.class));
    }

    // ── Slice 3: owner dashboard ─────────────────────────────────

    @Test
    @DisplayName("getMyArenas returns only the caller's arenas, with ownerId")
    void getMyArenas_onlyOwn() {
        when(arenaRepository.findByOwnerId(10L)).thenReturn(List.of(
                arena(1L, Arena.Sport.FOOTBALL, "Varanasi"),
                arena(2L, Arena.Sport.BADMINTON, "Lucknow")));

        var mine = arenaService.getMyArenas(10L, "ARENA_OWNER");

        assertThat(mine).hasSize(2);
        assertThat(mine).allSatisfy(a -> assertThat(a.getOwnerId()).isEqualTo(10L));
        verify(arenaRepository).findByOwnerId(10L);
    }

    @Test
    @DisplayName("A PLAYER cannot list owner arenas")
    void getMyArenas_player_throws() {
        assertThatThrownBy(() -> arenaService.getMyArenas(10L, "PLAYER"))
                .isInstanceOf(UnauthorizedArenaAccessException.class);
        verify(arenaRepository, never()).findByOwnerId(any());
    }

    @Test
    @DisplayName("Delete is refused (409) when future bookings exist")
    void deleteArena_futureBookings_throws() {
        when(arenaRepository.findById(1L)).thenReturn(
                Optional.of(arena(1L, Arena.Sport.FOOTBALL, "Varanasi")));
        when(bookingClient.upcomingBookingCount(1L)).thenReturn(2L);

        assertThatThrownBy(() -> arenaService.deleteArena(1L, 10L))
                .isInstanceOf(com.arenafinder.arena.exception.ArenaException
                        .ArenaHasFutureBookingsException.class);
        verify(arenaRepository, never()).delete(any(Arena.class));
    }

    @Test
    @DisplayName("Delete fails closed when booking-service is unreachable")
    void deleteArena_bookingServiceDown_failsClosed() {
        when(arenaRepository.findById(1L)).thenReturn(
                Optional.of(arena(1L, Arena.Sport.FOOTBALL, "Varanasi")));
        when(bookingClient.upcomingBookingCount(1L)).thenThrow(
                new com.arenafinder.arena.exception.ArenaException
                        .BookingServiceUnavailableException(new RuntimeException("down")));

        assertThatThrownBy(() -> arenaService.deleteArena(1L, 10L))
                .isInstanceOf(com.arenafinder.arena.exception.ArenaException
                        .BookingServiceUnavailableException.class);
        verify(arenaRepository, never()).delete(any(Arena.class));
    }
}
