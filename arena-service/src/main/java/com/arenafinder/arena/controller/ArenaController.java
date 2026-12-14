package com.arenafinder.arena.controller;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.arenafinder.arena.dto.ArenaDTOs.ArenaResponse;
import com.arenafinder.arena.dto.ArenaDTOs.CreateArenaRequest;
import com.arenafinder.arena.dto.ArenaDTOs.UpdateArenaRequest;
import com.arenafinder.arena.model.Arena;
import com.arenafinder.arena.service.ArenaService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@RestController
@RequestMapping("/arenas")
@RequiredArgsConstructor
@Slf4j
public class ArenaController {

    private final ArenaService arenaService;

    @GetMapping("/nearby")
    public ResponseEntity<List<ArenaResponse>> getArenasNearby(
            @RequestParam Double lat,
            @RequestParam Double lng,
            @RequestParam Double radiusKm,
            @RequestParam(required = false) String sport) {
        return ResponseEntity.ok(arenaService.getArenasNearby(lat, lng, radiusKm, sport));
    }

    @GetMapping
    public ResponseEntity<List<ArenaResponse>> getAllArenas(
            @RequestParam(required = false) String sport,
            @RequestParam(required = false) String city) {

        if (sport != null && city != null) {
            return ResponseEntity
                    .ok(arenaService.getArenasByCityAndSport(city, Arena.Sport.valueOf(sport.toUpperCase())));
        } else if (sport != null) {
            return ResponseEntity.ok(arenaService.getArenasBySport(Arena.Sport.valueOf(sport.toUpperCase())));
        } else if (city != null) {
            return ResponseEntity.ok(arenaService.getArenasByCity(city));
        }
        return ResponseEntity.ok(arenaService.getAllArenas());
    }

    /**
     * Slice 3: the logged-in owner's arenas. NOTE: GET /arenas/**
     * is public at the gateway EXCEPT this path (gateway excludes
     * /arenas/mine), so X-User-Id here comes from the verified JWT.
     * The role is re-checked in the service.
     */
    @GetMapping("/mine")
    public ResponseEntity<List<ArenaResponse>> getMyArenas(
            @RequestHeader("X-User-Id") Long ownerId,
            @RequestHeader(value = "X-User-Role", required = false) String role) {
        return ResponseEntity.ok(arenaService.getMyArenas(ownerId, role));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ArenaResponse> getArenaById(@PathVariable Long id) {
        return ResponseEntity.ok(arenaService.getArenaById(id));
    }

    @GetMapping("/city/{city}")
    public ResponseEntity<List<ArenaResponse>> getArenasByCity(@PathVariable String city) {
        return ResponseEntity.ok(arenaService.getArenasByCity(city));
    }

    @PostMapping
    public ResponseEntity<ArenaResponse> createArena(
            @Valid @RequestBody CreateArenaRequest request,
            @RequestHeader("X-User-Id") Long ownerId,
            @RequestHeader(value = "X-User-Role", required = false) String role) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(arenaService.createArena(request, ownerId, role));
    }

    @PutMapping("/{id}")
    public ResponseEntity<ArenaResponse> updateArena(
            @PathVariable Long id,
            @Valid @RequestBody UpdateArenaRequest request,
            @RequestHeader("X-User-Id") Long ownerId) {
        return ResponseEntity.ok(arenaService.updateArena(id, request, ownerId));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteArena(
            @PathVariable Long id,
            @RequestHeader("X-User-Id") Long ownerId) {
        arenaService.deleteArena(id, ownerId);
        return ResponseEntity.noContent().build();
    }
}