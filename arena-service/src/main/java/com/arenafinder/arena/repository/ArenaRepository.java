package com.arenafinder.arena.repository;

import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import com.arenafinder.arena.model.Arena;

@Repository
public interface ArenaRepository extends JpaRepository<Arena, Long> {

    // IgnoreCase: typing "lucknow" must find "Lucknow" — the old
    // findByCity / findByCityAndSport were case-sensitive, so a
    // lowercase city search returned nothing.
    List<Arena> findByCityIgnoreCase(String city);
    boolean existsByCity(String city);
    // A BOTH arena hosts every sport, so a sport search must match
    // the sport OR BOTH — an exact findBySport never returns BOTH
    // arenas for a FOOTBALL or BADMINTON search (CHANGES.md §13 B).
    List<Arena> findBySportIn(List<Arena.Sport> sports);

    boolean existsBySport(Arena.Sport sport);

    /** Slice 3: the owner's own arenas (GET /arenas/mine). */
    List<Arena> findByOwnerId(Long ownerId);
}