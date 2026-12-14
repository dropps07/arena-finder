/**
 * Arena Finder — frontend (rewritten).
 *
 * This file was rewritten from scratch during the SWE-intern hardening
 * pass. The old app.js (878 lines) is gone because it was broken
 * beyond sensible repair — see frontend/README.md for the full list.
 * The short version:
 *  - It called the backend with no Authorization header, got 401, and
 *    silently fell back to fake "demo" arenas and a fake login.
 *  - It sent `bookingDate` where the API expects `date`, read
 *    `data.user` where the API returns a flat login response, sent
 *    roles (ROLE_USER) the backend does not recognise, and offered
 *    sports (BASKETBALL/TENNIS/SWIMMING) the backend enum does not
 *    have — so login, search and booking all failed on a real backend.
 *
 * This version talks ONLY to the API Gateway (http://localhost:8080
 * by default), sends the JWT on every protected call, uses the real
 * field names, and shows a clear error banner when the backend is
 * down instead of inventing data.
 *
 * TOKEN STORAGE: JWT lives in an httpOnly af_token cookie set by
 * auth-service; JavaScript never sees or stores it. Requests use
 * credentials:'include' plus X-CSRF-Protection on mutations.
 * Only non-secret profile display data is kept in localStorage.
 */

'use strict';

/* ------------------------------------------------------------------ */
/* Configuration                                                       */
/* ------------------------------------------------------------------ */

// Override with `window.ARENA_FINDER_API = "http://<host>:8080"` before
// this script loads. Local dev talks to the gateway on :8080; any
// other host uses same-origin (Caddy proxies API paths to the
// gateway in production — see HOSTING.md / Caddyfile).
const API_BASE = (window.ARENA_FINDER_API
    || (['localhost', '127.0.0.1'].includes(window.location.hostname)
        ? 'http://localhost:8080' : '')).replace(/\/$/, '');

// Migration: remove any pre-cookie JWT left in localStorage.
localStorage.removeItem('af_token');
const USER_KEY = 'af_user';

/* ------------------------------------------------------------------ */
/* State                                                               */
/* ------------------------------------------------------------------ */

const state = {
    token: null, // cookie session; truthiness mirrors logged-in user below
    user: JSON.parse(localStorage.getItem(USER_KEY) || 'null'),
    arenas: [],          // last loaded list from GET /arenas
    arenaById: new Map(),
    currentArena: null,  // arena open in the booking modal
    detailArena: null,   // arena open in the detail view
    selectedSlot: null,  // "HH:mm" start time chosen in the modal
    backendDown: false,
    // Near-me mode: true while the list shows GET /arenas/nearby
    // results for the user's own location (nearest-first).
    nearMe: false,
    nearMeCoords: null,  // { lat, lng } of the last Near-me lookup
    // Client-side listing filters (District-style "Filter by" modal).
    // Must exist from load: renderArenas -> applyClientFilters
    // destructures state.filters on the very first load, before any
    // filter is ever opened or cleared.
    filters: { sort: '', surfaces: new Set(), dimensions: new Set() },
    ownerArenas: [],     // GET /arenas/mine (owner dashboard)
    editingArenaId: null, // null = create, id = edit
    holdTimer: null,     // 1s countdown ticker for PENDING holds
    // "bookingId:holdExpiresAt" keys whose expiry already triggered
    // a bookings reload. Without this, an expired-but-still-PENDING
    // hold reloads -> re-renders -> countdown ticks at zero ->
    // reloads ... an infinite GET /bookings/my loop (~9000/min
    // seen live 2026-12-14, which then tripped the rate limiter).
    holdExpiryReloadedFor: new Set(),
    bookingsLoading: false,   // coalesce concurrent loadMyBookings()
    bookingsReloadQueued: false,
    arenasLoading: false,     // coalesce concurrent loadArenas()
    arenasReloadQueued: false,
};

/* ------------------------------------------------------------------ */
/* Small DOM helpers — everything user-controlled goes through these,  */
/* never innerHTML, so an arena name cannot become an XSS payload.     */
/* ------------------------------------------------------------------ */

const $ = (id) => document.getElementById(id);

function el(tag, text, className) {
    const node = document.createElement(tag);
    if (text != null) node.textContent = text;
    if (className) node.className = className;
    return node;
}

function showSection(id) {
    document.querySelectorAll('.app-section').forEach((s) => s.classList.remove('active'));
    $(id).classList.add('active');
    document.querySelectorAll('.nav-link').forEach((a) =>
        a.classList.toggle('active', a.dataset.target === id));
}

/* ------------------------------------------------------------------ */
/* API layer — every call goes through the gateway, with the JWT.      */
/* ------------------------------------------------------------------ */

class ApiError extends Error {
    constructor(status, message) {
        super(message);
        this.status = status;
    }
}

async function api(path, { method = 'GET', body = null, auth = true, headers: extraHeaders = {} } = {}) {
    const headers = { 'Content-Type': 'application/json', ...extraHeaders };
    if (method !== 'GET') headers['X-CSRF-Protection'] = '1';

    let res;
    try {
        res = await fetch(API_BASE + path, {
            method,
            credentials: 'include',
            headers,
            body: body ? JSON.stringify(body) : null,
        });
    } catch (e) {
        // Network error / connection refused — the backend is down.
        setBackendDown(true);
        throw new ApiError(0, 'Cannot reach the backend at ' + API_BASE + '. Is the stack running?');
    }

    if (res.status === 401) {
        // Token expired or invalid — log out and ask to log in again.
        clearSession();
        renderAuthHeader();
        throw new ApiError(401, 'Your session has expired. Please log in again.');
    }

    let data = null;
    const text = await res.text();
    if (text) {
        try { data = JSON.parse(text); } catch { data = null; }
    }

    if (!res.ok) {
        const message = (data && (data.message || data.error)) ||
            ('Request failed (' + res.status + ')');
        throw new ApiError(res.status, message);
    }
    return data;
}

/* ------------------------------------------------------------------ */
/* Backend availability banner                                         */
/* ------------------------------------------------------------------ */

function setBackendDown(down) {
    if (state.backendDown === down) return;
    state.backendDown = down;
    const banner = $('backend-banner');
    if (!banner) return;
    if (down) {
        banner.textContent = 'Backend is not reachable at ' + API_BASE +
            ' — start the stack (see README) and refresh this page. ' +
            'Nothing shown here is real data while the backend is down.';
        banner.hidden = false;
    } else {
        banner.hidden = true;
    }
}

async function checkBackend() {
    try {
        await fetch(API_BASE + '/actuator/health');
        setBackendDown(false);
    } catch {
        setBackendDown(true);
    }
}

/* ------------------------------------------------------------------ */
/* Toasts                                                              */
/* ------------------------------------------------------------------ */

function toast(message, kind = 'info') {
    const container = $('notification-container');
    // style.css toast variants are .success / .info / .danger.
    const variant = kind === 'error' ? 'danger' : (kind === 'success' ? 'success' : 'info');
    const note = el('div', message, 'toast toast-' + variant);
    container.appendChild(note);
    setTimeout(() => note.remove(), 5000);
}

/* ------------------------------------------------------------------ */
/* Auth                                                                */
/* ------------------------------------------------------------------ */

function saveSession(data) {
    // Token is in the httpOnly cookie; never store it in JS storage.
    state.token = null;
    state.user = { id: data.userId, email: data.email, name: data.name, role: data.role };
    localStorage.removeItem('af_token');
    localStorage.setItem(USER_KEY, JSON.stringify(state.user));
}

function clearSession() {
    state.token = null;
    state.user = null;
    localStorage.removeItem('af_token');
    localStorage.removeItem(USER_KEY);
}

function renderAuthHeader() {
    // Owner dashboard nav: only for ARENA_OWNER accounts. This is
    // cosmetic — the API enforces ownership server-side either way.
    const ownerNav = $('nav-owner');
    if (ownerNav) {
        ownerNav.hidden = !(state.user && state.user.role === 'ARENA_OWNER');
    }
    const container = $('auth-header-container');
    container.replaceChildren();
    if (state.user) {
        const label = el('span', 'Hi, ' + state.user.name + ' (' + state.user.role + ')', 'user-greeting');
        const logout = el('button', 'Logout', 'btn btn-outline');
        logout.addEventListener('click', async () => {
            try { await api('/auth/logout', { method: 'POST', auth: false }); } catch (e) { /* cookie may already be gone */ }
            clearSession();
            renderAuthHeader();
            showSection('home-section');
            loadMyBookings();
            toast('Logged out.');
        });
        container.append(label, logout);
    } else {
        const login = el('button', 'Log in', 'btn btn-outline');
        login.id = 'btn-login-open';
        login.addEventListener('click', () => openModal('login-modal'));
        const signup = el('button', 'Sign up', 'btn btn-primary');
        signup.id = 'btn-register-open';
        signup.addEventListener('click', () => openModal('register-modal'));
        container.append(login, signup);
    }
}

async function handleLogin(event) {
    event.preventDefault();
    try {
        const data = await api('/auth/login', {
            method: 'POST',
            auth: false,
            body: {
                email: $('login-email').value.trim(),
                password: $('login-password').value,
            },
        });
        saveSession(data);
        renderAuthHeader();
        closeModal('login-modal');
        toast('Welcome back, ' + state.user.name + '!');
        loadMyBookings();
    } catch (e) {
        toast('Login failed: ' + e.message, 'error');
    }
}

async function handleRegister(event) {
    event.preventDefault();
    try {
        const data = await api('/auth/register', {
            method: 'POST',
            auth: false,
            body: {
                name: $('register-name').value.trim(),
                email: $('register-email').value.trim(),
                password: $('register-password').value,
                // Backend roles are PLAYER / ARENA_OWNER. The old form
                // sent ROLE_USER / ROLE_OWNER, which silently became PLAYER.
                role: $('register-role').value,
            },
        });
        saveSession(data);
        renderAuthHeader();
        closeModal('register-modal');
        toast('Account created — welcome, ' + state.user.name + '!');
        loadMyBookings();
    } catch (e) {
        toast('Registration failed: ' + e.message, 'error');
    }
}

/* ------------------------------------------------------------------ */
/* Arenas — list, search, details                                      */
/* ------------------------------------------------------------------ */

/**
 * Drop duplicate arenas, keeping the first copy: same id, or same
 * name+city (case-insensitive). Defence in depth — the backend
 * now dedupes seeds and enforces a unique index on
 * (lower(name), lower(city)) in data.sql, but a DB that has not
 * restarted since that fix can still return the same turf 3x,
 * and the listing must never show it 3x. First copy wins, so
 * callers sort first when order matters (nearby: nearest copy).
 */
function dedupeArenas(arenas) {
    const seenIds = new Set();
    const seenNameCity = new Set();
    const out = [];
    for (const arena of arenas || []) {
        if (arena == null) continue;
        const nameCity = String(arena.name || '').trim().toLowerCase() + '|'
            + String(arena.city || '').trim().toLowerCase();
        if ((arena.id != null && seenIds.has(arena.id)) || seenNameCity.has(nameCity)) {
            continue;
        }
        if (arena.id != null) seenIds.add(arena.id);
        seenNameCity.add(nameCity);
        out.push(arena);
    }
    return out;
}

async function loadArenas() {
    // Coalesce, like loadMyBookings: never run two GET /arenas at
    // once (chip click + search click + initial load used to race,
    // and whichever response landed last won — possibly a stale
    // one). A call made while one is in flight queues exactly one
    // follow-up, which re-reads the search inputs, so the final
    // render always matches the latest search.
    if (state.arenasLoading) {
        state.arenasReloadQueued = true;
        return;
    }
    state.arenasLoading = true;
    try {
        await loadArenasOnce();
    } finally {
        state.arenasLoading = false;
        if (state.arenasReloadQueued) {
            state.arenasReloadQueued = false;
            loadArenas();
        }
    }
}

async function loadArenasOnce() {
    // A city/sport search always exits Near-me mode (and hides the
    // Clear button) — the list goes back to the normal title.
    exitNearMeMode();
    const container = $('arenas-container');
    const city = $('search-city').value.trim();
    const sport = $('search-sport').value;

    // GET /arenas is public at the gateway, so this works logged out.
    const params = new URLSearchParams();
    if (city) params.set('city', city);
    if (sport) params.set('sport', sport);
    const query = params.toString() ? '?' + params.toString() : '';

    state.lastSearch = { city, sport };
    updateListingTitle();
    updateLocationPill();
    container.replaceChildren(el('div', 'Loading arenas…', 'loader-container'));
    try {
        const arenas = dedupeArenas(await api('/arenas' + query, { auth: false }));
        state.arenas = arenas;
        state.arenaById = new Map(arenas.map((a) => [a.id, a]));
        buildFilterOptions(arenas);
        renderArenas(arenas);
        setBackendDown(false);
    } catch (e) {
        container.replaceChildren();
        container.appendChild(el('p', 'Could not load arenas: ' + e.message, 'error-message'));
        $('listing-count').textContent = '';
    }
}

/* ------------------------------------------------------------------ */
/* Listing title + location pill — District form: "{Sport} in        */
/* {City}", e.g. "Football Turf Grounds in Lucknow".                  */
/* ------------------------------------------------------------------ */

function updateListingTitle() {
    if (state.nearMe) {
        $('listing-title').textContent = 'Turfs near you';
        return;
    }
    const { city, sport } = state.lastSearch;
    let title;
    if (sport === 'FOOTBALL') title = 'Football Turf Grounds';
    else if (sport === 'BADMINTON') title = 'Badminton Courts';
    else title = 'Sports Arenas';
    if (city) title += ' in ' + city;
    $('listing-title').textContent = title;
}

function updateLocationPill() {
    $('location-city').textContent = state.nearMe ? 'Near you'
        : (state.lastSearch.city || 'All cities');
}

/* ------------------------------------------------------------------ */
/* Near me — browser geolocation + GET /arenas/nearby.                */
/*                                                                     */
/* Geolocation needs a secure context (https, or localhost —          */
/* localhost counts as one, so this works in local dev). The user's   */
/* coordinates are sent to our own backend only, for this one        */
/* lookup, and are never stored, logged, or shown to anyone else.    */
/* ------------------------------------------------------------------ */

function exitNearMeMode() {
    if (!state.nearMe) return;
    state.nearMe = false;
    state.nearMeCoords = null;
    $('btn-clear-near-me').hidden = true;
}

async function loadNearbyArenas(lat, lng) {
    const container = $('arenas-container');
    const sport = $('search-sport').value;

    // GET /arenas/nearby is public at the gateway, like /arenas.
    const params = new URLSearchParams({ lat: String(lat), lng: String(lng), radiusKm: '15' });
    if (sport) params.set('sport', sport);

    state.nearMe = true;
    state.nearMeCoords = { lat, lng };
    state.lastSearch = { city: '', sport };
    updateListingTitle();
    updateLocationPill();
    $('btn-clear-near-me').hidden = false;
    container.replaceChildren(el('div', 'Finding turfs near you…', 'loader-container'));
    try {
        const arenas = await api('/arenas/nearby?' + params.toString(), { auth: false });
        // The backend already sorts nearest-first; sort again here so
        // the order holds even if a row ever arrives without distanceKm.
        arenas.sort((a, b) => (a.distanceKm ?? Infinity) - (b.distanceKm ?? Infinity));
        const deduped = dedupeArenas(arenas);
        state.arenas = deduped;
        state.arenaById = new Map(deduped.map((a) => [a.id, a]));
        buildFilterOptions(deduped);
        renderArenas(deduped);
        setBackendDown(false);
        if (!deduped.length) toast('No turfs found within 15 km of you. Try searching by city instead.');
    } catch (e) {
        container.replaceChildren();
        container.appendChild(el('p', 'Could not load arenas: ' + e.message, 'error-message'));
        $('listing-count').textContent = '';
    }
}

function handleNearMe() {
    if (!('geolocation' in navigator)) {
        toast('Location is not available in this browser. Search by city instead.', 'error');
        return;
    }
    navigator.geolocation.getCurrentPosition(
        (pos) => loadNearbyArenas(pos.coords.latitude, pos.coords.longitude),
        (err) => {
            // Never crash, never fake a location: explain plainly and
            // fall back to the normal city search.
            let message;
            if (err.code === err.PERMISSION_DENIED) {
                message = 'Location permission was denied. Allow location access for this site in your browser settings, then try Near me again.';
            } else if (err.code === err.POSITION_UNAVAILABLE) {
                message = 'Your location could not be determined right now. Search by city instead.';
            } else {
                message = 'Finding your location timed out. Search by city instead.';
            }
            toast(message, 'error');
            loadArenas();
        },
        { timeout: 10000, maximumAge: 60000 }
    );
}

/* ------------------------------------------------------------------ */
/* Filters — built from the data actually loaded, never invented.      */
/* Court Type = distinct arena.surface values. Dimension = the        */
/* "<n>-a-side" formats parsed out of arena.facilities.               */
/* ------------------------------------------------------------------ */

function dimensionTags(arena) {
    // "6-a-side" in facilities -> "6 vs 6"; deduped, in first-seen order.
    const out = [];
    for (const f of parseFacilities(arena)) {
        const m = f.match(/^(\d+)\s*-a-side$/i);
        if (m) {
            const label = m[1] + ' vs ' + m[1];
            if (!out.includes(label)) out.push(label);
        }
    }
    return out;
}

function buildFilterOptions(arenas) {
    const surfaces = [];
    for (const a of arenas) {
        if (a.surface && !surfaces.includes(a.surface)) surfaces.push(a.surface);
    }
    const dimensions = [];
    for (const a of arenas) {
        for (const d of dimensionTags(a)) if (!dimensions.includes(d)) dimensions.push(d);
    }
    renderFilterCheckboxes('filter-court-types', 'filter-surface', surfaces);
    renderFilterCheckboxes('filter-dimensions', 'filter-dimension', dimensions);
}

function renderFilterCheckboxes(containerId, name, values) {
    const container = $(containerId);
    container.replaceChildren();
    if (!values.length) {
        container.appendChild(el('p', 'None in the current results.', 'filter-empty'));
        return;
    }
    for (const value of values) {
        const label = el('label', null, 'filter-option');
        const box = document.createElement('input');
        box.type = 'checkbox';
        box.name = name;
        box.value = value;
        box.checked = state.filters.surfaces.has(value) || state.filters.dimensions.has(value);
        label.append(box, document.createTextNode(value));
        container.appendChild(label);
    }
}

function readFilterModal() {
    const sort = document.querySelector('input[name="filter-sort"]:checked');
    state.filters.sort = sort ? sort.value : '';
    state.filters.surfaces = new Set(
        [...document.querySelectorAll('input[name="filter-surface"]:checked')].map((b) => b.value));
    state.filters.dimensions = new Set(
        [...document.querySelectorAll('input[name="filter-dimension"]:checked')].map((b) => b.value));
}

function clearFilters() {
    state.filters = { sort: '', surfaces: new Set(), dimensions: new Set() };
    document.querySelectorAll('#filter-modal input[type="radio"]').forEach((r) => { r.checked = r.value === ''; });
    document.querySelectorAll('#filter-modal input[type="checkbox"]').forEach((c) => { c.checked = false; });
    renderArenas(state.arenas);
}

function applyClientFilters(arenas) {
    let out = arenas.slice();
    const { sort, surfaces, dimensions } = state.filters || { sort: '', surfaces: new Set(), dimensions: new Set() };
    if (surfaces.size) out = out.filter((a) => surfaces.has(a.surface || ''));
    if (dimensions.size) {
        out = out.filter((a) => dimensionTags(a).some((d) => dimensions.has(d)));
    }
    if (sort === 'price-asc') out.sort((a, b) => a.pricePerHour - b.pricePerHour);
    else if (sort === 'price-desc') out.sort((a, b) => b.pricePerHour - a.pricePerHour);
    else if (sort === 'name-asc') out.sort((a, b) => a.name.localeCompare(b.name));
    return out;
}

/* ------------------------------------------------------------------ */
/* Arena cards — District anatomy: the whole card is one link to the   */
/* detail page. (1) photo area ~3:2 — the real self-hosted photo       */
/* when the arena has one (5 turfs), else the gradient placeholder     */
/* labelled "No photos yet" (a stock photo presented as the venue      */
/* would be fake). (2) bold name. (3) grey line "City • area" —      */
/* city + the first part of the address, NOT a distance: we have       */
/* no user location to measure from. Rating ("★ 4.7 (78 reviews)")    */
/* only when the arena has a real one. (4) pale-grey sport-tag        */
/* pills: the sport plus format tags parsed from facilities.           */
/* NOTHING else on the card — no price, no hours, no Book button.      */
/* Price and booking live on the detail page, as on District.          */
/* ------------------------------------------------------------------ */

function areaFirst(address) {
    return (address || '').split(',')[0].trim();
}

function cardTags(arena) {
    const tags = [sportLabel(arena.sport)];
    for (const d of dimensionTags(arena)) tags.push(d);
    const facilities = parseFacilities(arena);
    if (facilities.some((f) => f.toLowerCase() === 'box cricket')) tags.push('Box Cricket');
    return tags;
}

// Cover picture: real photo when the arena has one, otherwise a
// designed generic cover by sport — no card is ever empty, and a
// generic cover never claims to be that venue (alt text says so).
function coverFor(arena) {
    if (arena.photoUrl) {
        return { src: arena.photoUrl,
                 alt: arena.photoUrl.includes('generic-')
                     ? 'Illustrated ' + sportLabel(arena.sport).toLowerCase() + ' cover'
                     : arena.name + ' — venue photo' };
    }
    const src = arena.sport === 'BADMINTON'
        ? 'images/turfs/generic-badminton-court.jpg'
        : 'images/turfs/generic-football-night.jpg';
    return { src, alt: 'Illustrated ' + sportLabel(arena.sport).toLowerCase() + ' cover' };
}

function renderArenas(arenas) {
    const container = $('arenas-container');
    container.replaceChildren();
    // Dedupe here too, not only in the loaders: filter re-renders
    // pass state.arenas straight back in, and no path may ever
    // paint the same venue twice.
    const shown = applyClientFilters(dedupeArenas(arenas));
    $('listing-count').textContent = shown.length + (shown.length === 1 ? ' venue' : ' venues');

    if (!shown.length) {
        container.appendChild(el('p', 'No arenas match your search yet. Try another city or sport.', 'empty-state'));
        return;
    }

    for (const arena of shown) {
        const card = el('article', null, 'arena-card');
        card.setAttribute('role', 'link');
        card.tabIndex = 0;
        const open = () => openArenaDetail(arena);
        card.addEventListener('click', open);
        card.addEventListener('keydown', (e) => { if (e.key === 'Enter') open(); });

        // (1) Photo area, ~3:2 — real photo when the arena has one,
        // else the labelled placeholder.
        const cover = coverFor(arena);
        const img = document.createElement('img');
        img.className = 'arena-card-img arena-card-photo';
        img.src = cover.src;
        img.alt = cover.alt;
        img.loading = 'lazy';
        img.onerror = () => { img.src = 'images/turfs/generic-football-night.jpg'; };

        // (2) Bold name.
        const body = el('div', null, 'arena-card-body');
        body.appendChild(el('h3', arena.name, 'arena-card-title'));

        // (3) Grey line: city • area — or the distance in Near-me mode,
        // e.g. "2.3 km • Lucknow". distanceKm comes from /arenas/nearby
        // only; the plain /arenas list never sets it.
        const area = areaFirst(arena.address);
        const areaText = arena.city + (area ? ' • ' + area : '');
        body.appendChild(el('p',
            arena.distanceKm != null ? arena.distanceKm.toFixed(1) + ' km • ' + areaText : areaText,
            'arena-card-area'));

        // Rating, only when the arena has a real one — nothing when absent.
        const cardRating = ratingText(arena);
        if (cardRating) body.appendChild(el('p', cardRating, 'arena-card-rating'));

        // (4) Sport-tag pills.
        const tags = el('div', null, 'arena-card-tags');
        for (const tag of cardTags(arena)) tags.appendChild(el('span', tag, 'arena-tag'));
        body.appendChild(tags);

        card.append(img, body);
        container.appendChild(card);
    }
}

/* ------------------------------------------------------------------ */
/* Arena helpers — these were lost in the District landing rebuild:   */
/* cardTags/dimensionTags call them, and the detail view needs them.  */
/* ------------------------------------------------------------------ */

function parseFacilities(arena) {
    // facilities is a semicolon-separated string, e.g.
    // "6-a-side; box cricket; floodlights". Null/empty -> [].
    if (!arena || !arena.facilities) return [];
    return arena.facilities.split(';').map((f) => f.trim()).filter(Boolean);
}

function sportLabel(sport) {
    if (sport === 'FOOTBALL') return 'Football';
    if (sport === 'BADMINTON') return 'Badminton';
    if (sport === 'BOTH') return 'Football & Badminton';
    return sport || '';
}

/** Rating display, e.g. "★ 4.71 (78 reviews)". Only when the arena
 *  has a real rating (Google Places, §13 D) — null rating returns
 *  null and the caller shows nothing at all, never a 0 or a
 *  made-up score. Shown exactly as stored (4.85 stays 4.85, 4.70
 *  trims to 4.7): rounding to one decimal made the card and the
 *  AI assistant disagree (JS toFixed rounds 4.85 to 4.8, Java's
 *  formatter to 4.9), so neither rounds now. */
function ratingText(arena) {
    if (arena == null || arena.rating == null) return null;
    const stars = '★ ' + String(Number(Number(arena.rating).toFixed(2)));
    return arena.reviewCount != null
        ? stars + ' (' + arena.reviewCount + ' reviews)'
        : stars;
}

/* ------------------------------------------------------------------ */
/* Arena detail page — Playo-style venue page. Rendered only from     */
/* real API fields. Rating only when the arena has a real Google       */
/* Places rating (2 of 27 turfs); no invented description. Hero        */
/* shows the real self-hosted photo when photoUrl exists, otherwise    */
/* the gradient placeholder, labelled as such.                         */
/* ------------------------------------------------------------------ */

function openArenaDetail(arena) {
    state.detailArena = arena;
    renderArenaDetail(arena);
    showSection('arena-detail-section');
    window.scrollTo(0, 0);
}

function renderArenaDetail(arena) {
    const container = $('arena-detail-container');
    container.replaceChildren();

    // (a) Hero — the real self-hosted photo when one exists
    // (5 turfs, §13 D); otherwise the gradient placeholder, labelled.
    const cover = coverFor(arena);
    const photo = document.createElement('img');
    photo.className = 'detail-hero-photo';
    photo.src = cover.src;
    photo.alt = cover.alt;
    photo.onerror = () => { photo.src = 'images/turfs/generic-football-night.jpg'; };
    container.appendChild(photo);

    // (b) Header: name, area, rating (only when a real one exists),
    // sport badge, price/hour.
    const header = el('div', null, 'detail-header glass-panel');
    header.appendChild(el('h2', arena.name, 'detail-title'));
    header.appendChild(el('p', arena.city + ' • ' + arena.address, 'detail-area'));
    const rating = ratingText(arena);
    if (rating) header.appendChild(el('p', rating, 'detail-rating'));
    const meta = el('div', null, 'detail-meta');
    const badge = el('span', arena.sport, 'sport-badge detail-sport-badge ' + String(arena.sport).toLowerCase());
    const price = el('div', null, 'arena-price');
    price.append(el('span', 'Per hour'), el('span', '₹' + arena.pricePerHour));
    meta.append(badge, price);
    header.append(meta);
    container.appendChild(header);

    const body = el('div', null, 'detail-body');

    // (c) Timing.
    const timingRow = el('div', null, 'detail-row glass-panel');
    timingRow.appendChild(el('span', 'Timing', 'detail-label'));
    const is24x7 = arena.openTime === '00:00' && arena.closeTime === '23:59';
    timingRow.appendChild(el('span',
        is24x7 ? '24 x 7 (00:00–23:59)' : arena.openTime + '–' + arena.closeTime, 'detail-value'));
    body.appendChild(timingRow);

    // (d) Location: address + Google Maps link + phone link.
    const locRow = el('div', null, 'detail-row glass-panel');
    locRow.appendChild(el('span', 'Location', 'detail-label'));
    const locBody = el('div', null, 'detail-loc-body');
    locBody.appendChild(el('p', arena.address + ', ' + arena.city, 'detail-value'));
    const maps = document.createElement('a');
    maps.className = 'detail-maps-link';
    maps.href = 'https://www.google.com/maps?q=' + arena.latitude + ',' + arena.longitude;
    maps.target = '_blank';
    maps.rel = 'noopener';
    maps.textContent = 'Open in Google Maps';
    locBody.appendChild(maps);
    if (arena.phone) {
        const phone = document.createElement('a');
        phone.className = 'detail-phone-link';
        phone.href = 'tel:' + String(arena.phone).replace(/[^+\d]/g, '');
        phone.textContent = 'Call ' + arena.phone;
        locBody.appendChild(phone);
    }
    locRow.appendChild(locBody);
    body.appendChild(locRow);

    // (e) Sports Available — clicking the sport chip toggles the price chart.
    const sportsSection = el('div', null, 'detail-section glass-panel');
    sportsSection.appendChild(el('h3', 'Sports here', 'detail-section-title'));
    sportsSection.appendChild(el('p', 'Pick a sport to see its hourly price.', 'detail-hint'));
    const sportChip = el('button', sportLabel(arena.sport), 'detail-chip detail-sport-chip');
    const priceChart = el('div', null, 'detail-price-chart');
    priceChart.append(el('span', sportLabel(arena.sport) + ' — hourly rate', 'detail-price-label'));
    priceChart.appendChild(el('span', '₹' + arena.pricePerHour + ' / hour', 'detail-price-value'));
    priceChart.hidden = true;
    sportChip.addEventListener('click', () => { priceChart.hidden = !priceChart.hidden; });
    sportsSection.append(sportChip, priceChart);
    body.appendChild(sportsSection);

    // (f) Amenities — only when facilities exist.
    const facilities = parseFacilities(arena);
    if (facilities.length) {
        const amenSection = el('div', null, 'detail-section glass-panel');
        amenSection.appendChild(el('h3', 'Amenities', 'detail-section-title'));
        const chips = el('div', null, 'detail-chips');
        for (const f of facilities) chips.appendChild(el('span', f, 'detail-chip'));
        amenSection.appendChild(chips);
        body.appendChild(amenSection);
    }

    // (g) About — factual summary from real fields only.
    const aboutSection = el('div', null, 'detail-section glass-panel');
    aboutSection.appendChild(el('h3', 'About this venue', 'detail-section-title'));
    const aboutParts = [sportLabel(arena.sport) + ' arena in ' + arena.city];
    if (arena.surface) aboutParts.push('Surface: ' + arena.surface);
    aboutParts.push('Open ' + arena.openTime + '–' + arena.closeTime);
    aboutParts.push('₹' + arena.pricePerHour + ' per hour');
    if (facilities.length) aboutParts.push('Facilities: ' + facilities.join(', '));
    aboutSection.appendChild(el('p', aboutParts.join('. ') + '.', 'detail-about'));
    body.appendChild(aboutSection);

    // (h) Book a slot — reuses the booking modal.
    const bookBtn = el('button', 'Book a slot', 'btn btn-primary btn-full detail-book-btn');
    bookBtn.addEventListener('click', () => openBookingModal(arena));
    body.appendChild(bookBtn);

    // (i) Related venues — same city, up to 4, excluding this one.
    const related = state.arenas.filter((a) => a.city === arena.city && a.id !== arena.id).slice(0, 4);
    if (related.length) {
        const relSection = el('div', null, 'detail-section glass-panel');
        relSection.appendChild(el('h3', 'More in ' + arena.city, 'detail-section-title'));
        const grid = el('div', null, 'related-grid');
        for (const rel of related) {
            const card = el('div', null, 'related-card');
            const name = el('h4', rel.name, 'related-name');
            name.addEventListener('click', () => openArenaDetail(rel));
            card.append(name, el('p', rel.city + ' • ₹' + rel.pricePerHour + '/hour', 'related-info'));
            grid.appendChild(card);
        }
        relSection.appendChild(grid);
        body.appendChild(relSection);
    }

    container.appendChild(body);
}

/* ------------------------------------------------------------------ */
/* Booking                                                             */
/* ------------------------------------------------------------------ */

function openBookingModal(arena) {
    if (!state.user) {
        toast('Please log in to book a slot.', 'error');
        openModal('login-modal');
        return;
    }
    state.currentArena = arena;
    state.selectedSlot = null;
    $('modal-arena-name').textContent = arena.name;
    $('modal-arena-sport').textContent = arena.sport;
    $('modal-arena-address').textContent = arena.address + ', ' + arena.city;
    $('modal-arena-price').textContent = String(arena.pricePerHour);
    $('summary-base-rate').textContent = String(arena.pricePerHour);

    const dateInput = $('booking-date');
    const today = new Date().toISOString().slice(0, 10);
    dateInput.min = today;
    dateInput.value = today;

    renderSlots();
    updatePriceSummary();
    openModal('booking-modal');
}

function toMinutes(hhmm) {
    const [h, m] = hhmm.split(':').map(Number);
    return h * 60 + m;
}

function fromMinutes(total) {
    const h = String(Math.floor(total / 60)).padStart(2, '0');
    const m = String(total % 60).padStart(2, '0');
    return h + ':' + m;
}

function durationHours() {
    return Number($('booking-duration').value);
}

/** 1-hour slots from the arena's real open/close times. A slot is
 *  only offered when the whole duration fits before closing — the
 *  old code offered fixed 07:00–22:00 slots and wrapped past
 *  midnight, producing end < start. */
function renderSlots() {
    const arena = state.currentArena;
    const container = $('slots-container');
    container.replaceChildren();
    if (!arena) return;

    const open = toMinutes(arena.openTime);
    const close = toMinutes(arena.closeTime);
    const duration = durationHours() * 60;
    const slots = [];
    for (let start = open; start + duration <= close; start += 60) slots.push(start);

    if (!slots.length) {
        container.appendChild(el('p', 'No slots fit the chosen duration within ' +
            arena.openTime + '–' + arena.closeTime + '.', 'empty-state'));
        return;
    }

    for (const start of slots) {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'slot-btn' + (state.selectedSlot === fromMinutes(start) ? ' active' : '');
        btn.textContent = fromMinutes(start) + ' – ' + fromMinutes(start + duration);
        btn.addEventListener('click', () => {
            state.selectedSlot = fromMinutes(start);
            renderSlots();
            updatePriceSummary();
        });
        container.appendChild(btn);
    }
}

function updatePriceSummary() {
    const arena = state.currentArena;
    if (!arena) return;
    const duration = durationHours();
    $('summary-duration').textContent = String(duration);
    $('summary-total-price').textContent = String(arena.pricePerHour * duration);
}

async function handleBookingSubmit(event) {
    event.preventDefault();
    const arena = state.currentArena;
    if (!arena) return;
    if (!state.selectedSlot) {
        toast('Pick a time slot first.', 'error');
        return;
    }
    const date = $('booking-date').value;
    if (!date) {
        toast('Pick a date first.', 'error');
        return;
    }
    const start = state.selectedSlot;
    const end = fromMinutes(toMinutes(start) + durationHours() * 60);

    // One Idempotency-Key per booking attempt: a double-click or a
    // retry after a network failure reuses the key, so the server
    // returns the original booking instead of creating a duplicate.
    // A changed slot/date is a new attempt and gets a fresh key.
    const attempt = arena.id + '|' + date + '|' + start + '|' + end;
    if (!state.pendingBookingKey || state.pendingBookingAttempt !== attempt) {
        state.pendingBookingKey = (crypto.randomUUID
            ? crypto.randomUUID()
            : 'web-' + Date.now() + '-' + Math.random().toString(36).slice(2));
        state.pendingBookingAttempt = attempt;
    }

    try {
        // Field names match CreateBookingRequest exactly: date (not
        // bookingDate), startTime, endTime, arenaId.
        const booking = await api('/bookings', {
            method: 'POST',
            body: { arenaId: arena.id, date, startTime: start, endTime: end },
            headers: { 'Idempotency-Key': state.pendingBookingKey },
        });
        state.pendingBookingKey = null;
        state.pendingBookingAttempt = null;
        closeModal('booking-modal');
        // Slice 1+2: the booking is a 15-minute PENDING hold, not a
        // confirmation. It only confirms after Razorpay payment is
        // verified server-side. Open Checkout straight away; if the
        // user dismisses it, "Pay now" in My Bookings resumes.
        toast('Slot held for 15 minutes — complete payment to confirm ' +
            arena.name + ' (₹' + booking.totalPrice + ').');
        showSection('bookings-section');
        loadMyBookings();
        payForBooking(booking);
    } catch (e) {
        // 409 = the slot is already taken; 400 = bad date/time.
        toast('Booking failed: ' + e.message, 'error');
    }
}

/* ------------------------------------------------------------------ */
/* My bookings                                                         */
/* ------------------------------------------------------------------ */

async function loadMyBookings() {
    // Coalesce: never run two GET /bookings/my at once. A call made
    // while one is in flight queues exactly one follow-up reload.
    if (state.bookingsLoading) {
        state.bookingsReloadQueued = true;
        return;
    }
    state.bookingsLoading = true;
    try {
        await loadMyBookingsOnce();
    } finally {
        state.bookingsLoading = false;
        if (state.bookingsReloadQueued) {
            state.bookingsReloadQueued = false;
            loadMyBookings();
        }
    }
}

async function loadMyBookingsOnce() {
    const tbody = $('bookings-tbody');
    if (!state.user) {
        tbody.replaceChildren();
        const row = document.createElement('tr');
        row.className = 'empty-state-row';
        const cell = document.createElement('td');
        cell.colSpan = 7;
        cell.appendChild(el('p', 'Please log in to view your booking history.', 'empty-state'));
        row.appendChild(cell);
        tbody.appendChild(row);
        return;
    }
    try {
        const bookings = await api('/bookings/my');
        renderBookings(bookings);
    } catch (e) {
        tbody.replaceChildren();
        const row = document.createElement('tr');
        const cell = document.createElement('td');
        cell.colSpan = 7;
        cell.appendChild(el('p', 'Could not load bookings: ' + e.message, 'error-message'));
        row.appendChild(cell);
        tbody.appendChild(row);
    }
}

function renderBookings(bookings) {
    const tbody = $('bookings-tbody');
    tbody.replaceChildren();
    stopHoldCountdown();

    if (!bookings.length) {
        const row = document.createElement('tr');
        const cell = document.createElement('td');
        cell.colSpan = 7;
        cell.appendChild(el('p', 'No bookings yet — pick an arena and book a slot.', 'empty-state'));
        row.appendChild(cell);
        tbody.appendChild(row);
        return;
    }

    for (const bk of bookings) {
        const arena = state.arenaById.get(bk.arenaId);
        const row = document.createElement('tr');

        const idCell = el('td', '#' + bk.id);
        const nameCell = el('td', arena ? arena.name : 'Arena #' + bk.arenaId);
        const whenCell = el('td', bk.date + ' ' + bk.startTime + '–' + bk.endTime);
        const priceCell = el('td', '₹' + bk.totalPrice);
        const statusCell = document.createElement('td');
        statusCell.appendChild(el('span', bk.status,
            'status-tag ' + String(bk.status).toLowerCase()));

        // Payment chip (slice 2): UNPAID / PAID / REFUNDED /
        // PARTIALLY_REFUNDED, straight from the API.
        const paymentStatus = bk.paymentStatus || 'UNPAID';
        const paymentCell = document.createElement('td');
        paymentCell.appendChild(el('span', paymentStatus.replace('_', ' '),
            'status-tag ' + paymentStatus.toLowerCase()));

        const actionCell = document.createElement('td');
        actionCell.className = 'booking-actions';

        if (bk.status === 'PENDING' && paymentStatus === 'UNPAID') {
            const pay = el('button', 'Pay now', 'btn btn-primary btn-sm');
            pay.addEventListener('click', () => payForBooking(bk));
            actionCell.appendChild(pay);
            if (bk.holdExpiresAt) {
                const countdown = el('span', '', 'hold-countdown');
                countdown.dataset.holdExpiresAt = bk.holdExpiresAt;
                countdown.dataset.bookingId = bk.id;
                actionCell.appendChild(countdown);
            }
        }
        // Every CONFIRMED/PENDING row gets a cancel control. When
        // the slot has started it is a DISABLED button explaining
        // why — the old code rendered nothing at all, which read
        // as "cancel is broken" (live bug 2026-12-15).
        const action = cancelAction(bk);
        if (action) {
            const cancel = el('button', action.label, 'btn btn-outline btn-sm');
            cancel.disabled = action.disabled;
            if (action.disabled) {
                cancel.title = 'This slot has already started, so the booking can no longer be cancelled.';
            } else {
                cancel.addEventListener('click', () => cancelBooking(bk, cancel));
            }
            actionCell.appendChild(cancel);
        }

        row.append(idCell, nameCell, whenCell, priceCell, statusCell, paymentCell, actionCell);
        tbody.appendChild(row);
    }
    startHoldCountdown();
}

/**
 * Slot start as a Date, or null when date/startTime cannot be
 * parsed. startTime arrives as "HH:mm" from our own booking flow
 * but "HH:mm:ss" is equally possible (the API accepts what it
 * stored) — the old refundPreview appended ":00" blindly, turning
 * "18:00:00" into the invalid "18:00:00:00", a NaN date, and a
 * silently wrong label. Normalise first, then parse.
 */
function parseSlotStart(bk) {
    if (!bk || !bk.date || !bk.startTime) return null;
    let time = String(bk.startTime).trim();
    if (/^\d{1,2}:\d{2}$/.test(time)) time += ':00';
    if (!/^\d{1,2}:\d{2}:\d{2}$/.test(time)) return null;
    // Date parsing wants a two-digit hour ("T6:00:00" is invalid).
    if (time.indexOf(':') === 1) time = '0' + time;
    const slotStart = new Date(bk.date + 'T' + time);
    return Number.isNaN(slotStart.getTime()) ? null : slotStart;
}

/** True once the slot start has been reached (server: at start = started). */
function slotStarted(bk, now) {
    const slotStart = parseSlotStart(bk);
    if (!slotStart) return false; // unparseable: let the server decide
    return (now || new Date()) >= slotStart;
}

/**
 * Refund policy preview (slice 5, mirrors the server exactly):
 * cancel >=12h before slot start = full refund, <12h = 50%,
 * at/after start = cannot cancel (null). The server recomputes
 * and is the source of truth — this only labels the button.
 */
function refundPreview(bk, now) {
    const slotStart = parseSlotStart(bk);
    if (!slotStart) return null;
    const at = now || new Date();
    if (at >= slotStart) return null;
    const full = at <= new Date(slotStart.getTime() - 12 * 60 * 60 * 1000);
    return { full, amount: full ? bk.totalPrice : bk.totalPrice / 2 };
}

/**
 * The cancel control for a booking row: { label, disabled }, or
 * null for statuses that never cancel (CANCELLED etc.).
 * - PENDING, slot in future: "Cancel hold" (no payment taken).
 * - CONFIRMED + PAID, slot in future: refund preview label.
 * - CONFIRMED unpaid (legacy), slot in future: plain "Cancel".
 * - CONFIRMED/PENDING, slot started: DISABLED "Slot started —
 *   cannot cancel" — visible explanation, never a missing button
 *   (the old cancelLabel returned null here and the row silently
 *   had no cancel control at all).
 */
function cancelAction(bk, now) {
    if (!bk || (bk.status !== 'CONFIRMED' && bk.status !== 'PENDING')) return null;
    if (slotStarted(bk, now)) {
        return { label: 'Slot started — cannot cancel', disabled: true };
    }
    if (bk.status === 'PENDING') return { label: 'Cancel hold', disabled: false };
    if (bk.paymentStatus !== 'PAID') return { label: 'Cancel', disabled: false };
    const preview = refundPreview(bk, now);
    if (!preview) return { label: 'Cancel', disabled: false }; // unparseable time; server decides
    return {
        label: 'Cancel · ' + (preview.full ? 'full' : '50%') +
            ' refund ₹' + preview.amount,
        disabled: false,
    };
}

function cancelLabel(bk, now) {
    const action = cancelAction(bk, now);
    return action ? action.label : null;
}


/* ------------------------------------------------------------------ */
/* In-app confirmation modal — replaces native confirm()/alert(),   */
/* which showed "localhost:3000 says" and ignored the design.        */
/* Resolves true only on the danger button; Esc, backdrop click and  */
/* "Keep" resolve false. Focus moves to Keep (safe default) and is   */
/* restored to the invoking button afterwards.                       */
/* ------------------------------------------------------------------ */
let confirmResolver = null;
let confirmReturnFocus = null;

function showConfirm({ title, message, keepLabel, confirmLabel }) {
    return new Promise((resolve) => {
        if (confirmResolver) confirmResolver(false);
        confirmResolver = resolve;
        confirmReturnFocus = document.activeElement;
        $('confirm-title').textContent = title;
        $('confirm-message').textContent = message;
        $('btn-confirm-keep').textContent = keepLabel;
        $('btn-confirm-yes').textContent = confirmLabel;
        openModal('confirm-modal');
        $('btn-confirm-keep').focus();
    });
}

function settleConfirm(value) {
    if (!confirmResolver) return;
    const resolve = confirmResolver;
    confirmResolver = null;
    closeModal('confirm-modal');
    if (confirmReturnFocus && confirmReturnFocus.focus) confirmReturnFocus.focus();
    confirmReturnFocus = null;
    resolve(value);
}

async function cancelBooking(bk, button) {
    if (bk.status === 'CONFIRMED' && bk.paymentStatus === 'PAID') {
        const preview = refundPreview(bk);
        const ok = await showConfirm({
            title: 'Cancel this booking?',
            message: preview
                ? 'Booking #' + bk.id + ' will be cancelled and ₹' +
                  preview.amount + ' refunded to your original payment ' +
                  'method (' + (preview.full ? 'full refund' : '50% refund') +
                  ' — 12h rule). The slot will be released.'
                : 'Booking #' + bk.id + ' will be cancelled and the slot released.',
            keepLabel: 'Keep booking',
            confirmLabel: preview
                ? 'Cancel and refund ₹' + preview.amount
                : 'Cancel booking',
        });
        if (!ok) return;
    }
    button.disabled = true;
    try {
        const result = await api('/bookings/' + bk.id + '/cancel', { method: 'PUT' });
        if (result.refundAmount != null) {
            toast('Booking #' + bk.id + ' cancelled — ₹' + result.refundAmount +
                ' refund issued.', 'success');
        } else {
            toast('Booking #' + bk.id + ' cancelled.');
        }
        loadMyBookings();
    } catch (e) {
        button.disabled = false;
        toast('Cancel failed: ' + e.message, 'error');
    }
}

/* Hold countdown: mm:ss left on each PENDING hold, ticking every
 * second. At zero the hold is dead server-side too — refresh the
 * list ONCE per expiry so the row flips to CANCELLED / loses
 * Pay now. The once-per-expiry guard is load-bearing: if the
 * server still returns the hold as PENDING after the refresh,
 * the re-rendered countdown ticks at zero again, and an
 * unguarded reload here loops forever hammering GET /bookings/my
 * (live bug 2026-12-14: ~9000 req/min, then rate_limited). */
function startHoldCountdown() {
    stopHoldCountdown(); // never stack intervals across re-renders
    const nodes = document.querySelectorAll('.hold-countdown');
    if (!nodes.length) return;
    const tick = () => {
        let anyLive = false;
        let newlyExpired = false;
        nodes.forEach((node) => {
            const msLeft = new Date(node.dataset.holdExpiresAt) - new Date();
            if (msLeft <= 0) {
                node.textContent = 'hold expired';
                const key = (node.dataset.bookingId || '?') + ':' +
                    node.dataset.holdExpiresAt;
                if (!state.holdExpiryReloadedFor.has(key)) {
                    state.holdExpiryReloadedFor.add(key);
                    newlyExpired = true;
                }
                return;
            }
            anyLive = true;
            const totalSeconds = Math.floor(msLeft / 1000);
            const mm = String(Math.floor(totalSeconds / 60)).padStart(2, '0');
            const ss = String(totalSeconds % 60).padStart(2, '0');
            node.textContent = 'pay within ' + mm + ':' + ss;
        });
        if (newlyExpired) {
            // Exactly one reload for this expiry (guard above);
            // the re-render restarts the countdown for any holds
            // still live, and already-expired ones stay inert.
            stopHoldCountdown();
            loadMyBookings();
        } else if (!anyLive) {
            stopHoldCountdown();
        }
        return newlyExpired;
    };
    const expiredOnFirstTick = tick();
    // If tick() kicked an expiry reload, the re-render starts its
    // own countdown — arming an interval here would tick detached
    // nodes. Only arm when a live hold remains on this render.
    const stillLive = [...nodes].some(
        (node) => new Date(node.dataset.holdExpiresAt) > new Date());
    if (stillLive && !expiredOnFirstTick) {
        state.holdTimer = setInterval(tick, 1000);
    }
}

function stopHoldCountdown() {
    if (state.holdTimer) {
        clearInterval(state.holdTimer);
        state.holdTimer = null;
    }
}

/**
 * Slice 2 checkout: create/reuse the Razorpay order server-side,
 * open Checkout.js, then post the result to the verify endpoint.
 * The booking confirms only when the server verifies the HMAC —
 * the handler firing in the browser proves nothing by itself.
 */
async function payForBooking(booking) {
    if (!window.Razorpay) {
        toast('Razorpay Checkout failed to load — check your connection and use Pay now again.', 'error');
        return;
    }
    let order;
    try {
        order = await api('/bookings/' + booking.id + '/payments/order', { method: 'POST' });
    } catch (e) {
        toast('Could not start payment: ' + e.message, 'error');
        loadMyBookings();
        return;
    }
    const checkout = new window.Razorpay({
        key: order.keyId,
        amount: order.amountPaise,
        currency: order.currency,
        name: 'Arena Finder',
        description: 'Booking #' + booking.id + ' · ' + booking.date + ' ' +
            booking.startTime + '–' + booking.endTime,
        order_id: order.orderId,
        prefill: state.user
            ? { name: state.user.name, email: state.user.email } : {},
        handler: async (response) => {
            try {
                const verified = await api(
                    '/bookings/' + booking.id + '/payments/verify', {
                        method: 'POST',
                        body: {
                            razorpayOrderId: response.razorpay_order_id,
                            razorpayPaymentId: response.razorpay_payment_id,
                            razorpaySignature: response.razorpay_signature,
                        },
                    });
                if (verified.bookingStatus === 'CONFIRMED') {
                    toast('Payment verified — booking #' + booking.id + ' confirmed!', 'success');
                } else {
                    toast('Payment received, booking status: ' + verified.bookingStatus);
                }
            } catch (e) {
                toast('Payment verification failed: ' + e.message +
                    ' — if money was deducted, the webhook will reconcile it.', 'error');
            }
            loadMyBookings();
        },
        modal: {
            ondismiss: () => {
                toast('Payment pending — your hold expires soon. Use Pay now in My Bookings to finish.');
                loadMyBookings();
            },
        },
    });
    checkout.on('payment.failed', (response) => {
        const reason = response && response.error && response.error.description;
        toast('Payment failed' + (reason ? ': ' + reason : '') +
            ' — your hold is kept until it expires, you can retry with Pay now.', 'error');
        loadMyBookings();
    });
    checkout.open();
}

/* ------------------------------------------------------------------ */
/* Owner dashboard (slices 3-4)                                        */
/* ------------------------------------------------------------------ */

function ownerRangeQuery() {
    const from = $('owner-from').value;
    const to = $('owner-to').value;
    const params = new URLSearchParams();
    if (from) params.set('from', from);
    if (to) params.set('to', to);
    const query = params.toString();
    return query ? '?' + query : '';
}

async function loadOwnerDashboard() {
    if (!state.user || state.user.role !== 'ARENA_OWNER') return;
    // Default period: this month so far.
    if (!$('owner-from').value) {
        const today = new Date();
        $('owner-from').value = today.toISOString().slice(0, 8) + '01';
        $('owner-to').value = today.toISOString().slice(0, 10);
    }
    try {
        const query = ownerRangeQuery();
        const [arenas, bookings, revenue] = await Promise.all([
            api('/arenas/mine'),
            api('/bookings/owner' + query),
            api('/bookings/owner/revenue' + query),
        ]);
        state.ownerArenas = arenas;
        // Keep the name lookup fresh for My Bookings too.
        arenas.forEach((a) => state.arenaById.set(a.id, a));
        renderOwnerDashboard(arenas, bookings, revenue);
    } catch (e) {
        toast('Could not load owner dashboard: ' + e.message, 'error');
    }
}

function renderOwnerDashboard(arenas, bookings, revenue) {
    const now = new Date();
    const upcoming = bookings.filter((b) =>
        (b.status === 'CONFIRMED' || b.status === 'PENDING') &&
        new Date(b.date + 'T' + b.endTime + ':00') > now).length;
    $('owner-stat-arenas').textContent = String(arenas.length);
    $('owner-stat-upcoming').textContent = String(upcoming);
    $('owner-stat-revenue').textContent = '₹' + revenue.totalRevenue;
    $('owner-stat-paid').textContent = String(revenue.paidCount);
    $('owner-revenue-detail').textContent =
        'Period ' + revenue.from + ' → ' + revenue.to + ' · ' +
        revenue.bookingCount + ' booking(s), ' + revenue.paidCount +
        ' paid · refunded ₹' + revenue.refundedAmount +
        (revenue.perArena && revenue.perArena.length
            ? ' · per arena: ' + revenue.perArena
                .map((a) => a.arenaName + ' ₹' + a.revenue).join(', ')
            : '');

    const arenasBody = $('owner-arenas-tbody');
    arenasBody.replaceChildren();
    if (!arenas.length) {
        arenasBody.appendChild(emptyRow(6, 'No arenas yet — add your first arena.'));
    }
    for (const arena of arenas) {
        const row = document.createElement('tr');
        const actions = document.createElement('td');
        actions.className = 'booking-actions';
        const edit = el('button', 'Edit', 'btn btn-outline btn-sm');
        edit.addEventListener('click', () => openArenaForm(arena));
        const del = el('button', 'Delete', 'btn btn-outline btn-sm');
        del.addEventListener('click', () => deleteArena(arena, del));
        actions.append(edit, del);
        row.append(
            el('td', arena.name),
            el('td', arena.city),
            el('td', arena.sport),
            el('td', '₹' + arena.pricePerHour),
            el('td', arena.openTime + '–' + arena.closeTime),
            actions);
        arenasBody.appendChild(row);
    }

    const bookingsBody = $('owner-bookings-tbody');
    bookingsBody.replaceChildren();
    if (!bookings.length) {
        bookingsBody.appendChild(emptyRow(6, 'No bookings in this period.'));
    }
    for (const bk of bookings) {
        const row = document.createElement('tr');
        const statusCell = document.createElement('td');
        statusCell.appendChild(el('span', bk.status,
            'status-tag ' + String(bk.status).toLowerCase()));
        const paymentCell = document.createElement('td');
        const paymentStatus = bk.paymentStatus || 'UNPAID';
        paymentCell.appendChild(el('span', paymentStatus.replace('_', ' '),
            'status-tag ' + paymentStatus.toLowerCase()));
        row.append(
            el('td', bk.date + ' ' + bk.startTime + '–' + bk.endTime),
            el('td', bk.arenaName || ('Arena #' + bk.arenaId)),
            el('td', 'User #' + bk.userId),
            el('td', '₹' + bk.totalPrice),
            statusCell,
            paymentCell);
        bookingsBody.appendChild(row);
    }
}

function emptyRow(colSpan, message) {
    const row = document.createElement('tr');
    const cell = document.createElement('td');
    cell.colSpan = colSpan;
    cell.appendChild(el('p', message, 'empty-state'));
    row.appendChild(cell);
    return row;
}

function openArenaForm(arena) {
    state.editingArenaId = arena ? arena.id : null;
    $('arena-modal-title').textContent = arena ? 'Edit arena' : 'Add arena';
    $('arena-name').value = arena ? arena.name : '';
    $('arena-address').value = arena ? arena.address : '';
    $('arena-city').value = arena ? arena.city : '';
    $('arena-sport').value = arena ? arena.sport : 'FOOTBALL';
    $('arena-open').value = arena ? arena.openTime : '06:00';
    $('arena-close').value = arena ? arena.closeTime : '22:00';
    $('arena-price').value = arena ? arena.pricePerHour : '';
    $('arena-lat').value = arena ? arena.latitude : '';
    $('arena-lng').value = arena ? arena.longitude : '';
    $('arena-phone').value = arena && arena.phone ? arena.phone : '';
    $('arena-surface').value = arena && arena.surface ? arena.surface : '';
    $('arena-facilities').value = arena && arena.facilities ? arena.facilities : '';
    openModal('arena-modal');
}

async function handleArenaSubmit(event) {
    event.preventDefault();
    const body = {
        name: $('arena-name').value.trim(),
        address: $('arena-address').value.trim(),
        city: $('arena-city').value.trim(),
        sport: $('arena-sport').value,
        openTime: $('arena-open').value,
        closeTime: $('arena-close').value,
        pricePerHour: Number($('arena-price').value),
        latitude: Number($('arena-lat').value),
        longitude: Number($('arena-lng').value),
        phone: $('arena-phone').value.trim() || null,
        surface: $('arena-surface').value.trim() || null,
        facilities: $('arena-facilities').value.trim() || null,
    };
    try {
        if (state.editingArenaId) {
            await api('/arenas/' + state.editingArenaId, { method: 'PUT', body });
            toast('Arena updated.', 'success');
        } else {
            await api('/arenas', { method: 'POST', body });
            toast('Arena added.', 'success');
        }
        closeModal('arena-modal');
        loadOwnerDashboard();
        loadArenas();
    } catch (e) {
        toast('Could not save arena: ' + e.message, 'error');
    }
}

async function deleteArena(arena, button) {
    const ok = await showConfirm({
        title: 'Delete this arena?',
        message: '"' + arena.name + '" will be removed from Discover. ' +
            'Arenas with future bookings cannot be deleted.',
        keepLabel: 'Keep arena',
        confirmLabel: 'Delete arena',
    });
    if (!ok) return;
    button.disabled = true;
    try {
        await api('/arenas/' + arena.id, { method: 'DELETE' });
        toast('Arena deleted.', 'success');
        loadOwnerDashboard();
        loadArenas();
    } catch (e) {
        // 409 = future bookings exist (delete guard) — surface it.
        button.disabled = false;
        toast('Delete failed: ' + e.message, 'error');
    }
}

/* ------------------------------------------------------------------ */
/* AI chat                                                             */
/* ------------------------------------------------------------------ */

function addChatMessage(text, who, isFallback = false) {
    const container = $('chat-messages-container');
    const msg = el('div', null, 'message ' + who);
    const bubble = el('div', text, 'bubble');
    msg.appendChild(bubble);
    // One deterministic assistant voice — no local/LLM label switch.
    msg.appendChild(el('span', 'Just now', 'message-time'));
    container.appendChild(msg);
    container.scrollTop = container.scrollHeight;
}

async function handleChatSend() {
    const input = $('chat-input');
    const message = input.value.trim();
    if (!message) return;
    input.value = '';
    addChatMessage(message, 'user');
    try {
        // api() sends the stored JWT (Authorization: Bearer ...) when
        // logged in, so the gateway verifies the user and the AI can
        // book as that user. Logged out, no token is sent and the
        // gateway answers 401 — handled below as a plain in-chat
        // message, never as a fake booking. The chat is NOT blocked
        // up front: the AI itself explains the login requirement.
        let chatSessionId = sessionStorage.getItem('arenaChatSessionId');
        if (!chatSessionId) {
            chatSessionId = (window.crypto && crypto.randomUUID)
                ? crypto.randomUUID()
                : 's-' + Date.now() + '-' + Math.random().toString(36).slice(2);
            sessionStorage.setItem('arenaChatSessionId', chatSessionId);
        }
        const data = await api('/ai/chat', {
            method: 'POST', body: { message, sessionId: chatSessionId },
        });
        addChatMessage(data.response, 'assistant', data.fallback === true);
        // The AI may just have created a hold — refresh My Bookings
        // and, when it did, take the user straight there to pay.
        if (state.user) loadMyBookings();
        if (/Held for you!/.test(data.response || '')) {
            toast('Slot held — pay from My Bookings within 15 minutes.', 'success');
            showSection('bookings-section');
            loadMyBookings();
        }
    } catch (e) {
        if (e.status === 401) {
            addChatMessage("You're not logged in, so I can't book anything for you yet. "
                + "Log in (top-right Login button) and ask me again — or browse Discover and use "
                + "the 'Book a slot' button on any arena's page. Once you're logged in I can book "
                + "the cheapest free slot for you, for example: 'Book me the cheapest football "
                + "turf in Lucknow this Saturday 6–8pm'.", 'assistant');
        } else {
            addChatMessage('Sorry — ' + e.message, 'assistant');
        }
    }
}

/* ------------------------------------------------------------------ */
/* Modals                                                              */
/* ------------------------------------------------------------------ */

function openModal(id) { $(id).classList.add('active'); }
function closeModal(id) { $(id).classList.remove('active'); }

/* ------------------------------------------------------------------ */
/* Wiring                                                              */
/* ------------------------------------------------------------------ */

document.addEventListener('DOMContentLoaded', () => {
    renderAuthHeader();
    $('btn-confirm-keep').addEventListener('click', () => settleConfirm(false));
    $('btn-confirm-yes').addEventListener('click', () => settleConfirm(true));
    $('confirm-modal').addEventListener('click', (e) => {
        if (e.target === $('confirm-modal')) settleConfirm(false);
    });
    document.addEventListener('keydown', (e) => {
        if (e.key === 'Escape' && confirmResolver) settleConfirm(false);
    });

    // Navigation
    document.querySelectorAll('.nav-link[data-target]').forEach((link) => {
        link.addEventListener('click', (e) => {
            e.preventDefault();
            showSection(link.dataset.target);
            if (link.dataset.target === 'bookings-section') loadMyBookings();
            if (link.dataset.target === 'owner-section') loadOwnerDashboard();
        });
    });

    // Search — city and sport only. The old radius slider was removed:
    // it collected a value nothing used. Radius now comes from Near me,
    // which calls /arenas/nearby with the browser's geolocation.
    $('btn-search').addEventListener('click', loadArenas);
    $('btn-near-me').addEventListener('click', handleNearMe);
    $('btn-clear-near-me').addEventListener('click', () => loadArenas());
    document.querySelectorAll('.filters-chips .chip').forEach((chip) => {
        chip.addEventListener('click', () => {
            document.querySelectorAll('.filters-chips .chip').forEach((c) => c.classList.remove('active'));
            chip.classList.add('active');
            $('search-sport').value = chip.dataset.filter === 'all' ? '' : chip.dataset.filter;
            loadArenas();
        });
    });

    // Header search icon focuses the city field; the location pill
    // triggers Near me (browser geolocation + /arenas/nearby).
    const focusCitySearch = () => {
        showSection('home-section');
        const input = $('search-city');
        $('search-panel').scrollIntoView({ behavior: 'smooth', block: 'center' });
        input.focus();
        input.select();
    };
    $('btn-header-search').addEventListener('click', focusCitySearch);
    $('location-pill').addEventListener('click', handleNearMe);

    // Filter modal — District-style "Filter by".
    $('btn-open-filters').addEventListener('click', () => openModal('filter-modal'));
    $('btn-close-filter-modal').addEventListener('click', () => closeModal('filter-modal'));
    $('btn-apply-filters').addEventListener('click', () => {
        readFilterModal();
        renderArenas(state.arenas);
        closeModal('filter-modal');
    });
    $('btn-clear-filters').addEventListener('click', () => {
        clearFilters();
        closeModal('filter-modal');
    });

    // Owner dashboard (slices 3-4)
    $('btn-add-arena').addEventListener('click', () => openArenaForm(null));
    $('btn-owner-apply').addEventListener('click', loadOwnerDashboard);
    $('arena-form').addEventListener('submit', handleArenaSubmit);
    $('btn-close-arena-modal').addEventListener('click', () => closeModal('arena-modal'));

    // Booking modal
    $('booking-duration').addEventListener('change', () => { renderSlots(); updatePriceSummary(); });
    $('booking-form').addEventListener('submit', handleBookingSubmit);
    $('btn-close-booking-modal').addEventListener('click', () => closeModal('booking-modal'));

    // Arena detail — back to the Discover list.
    $('btn-detail-back').addEventListener('click', () => showSection('home-section'));

    // Auth modals
    $('login-form').addEventListener('submit', handleLogin);
    $('register-form').addEventListener('submit', handleRegister);
    $('btn-close-login-modal').addEventListener('click', () => closeModal('login-modal'));
    $('btn-close-register-modal').addEventListener('click', () => closeModal('register-modal'));
    $('link-to-register').addEventListener('click', (e) => {
        e.preventDefault();
        closeModal('login-modal');
        openModal('register-modal');
    });
    $('link-to-login').addEventListener('click', (e) => {
        e.preventDefault();
        closeModal('register-modal');
        openModal('login-modal');
    });

    // AI chat
    $('btn-chat-send').addEventListener('click', handleChatSend);
    $('chat-input').addEventListener('keydown', (e) => { if (e.key === 'Enter') handleChatSend(); });
    document.querySelectorAll('.suggestion-btn').forEach((btn) => {
        btn.addEventListener('click', () => {
            $('chat-input').value = btn.dataset.query;
            handleChatSend();
        });
    });

    // Close a modal by clicking its backdrop.
    document.querySelectorAll('.modal').forEach((modal) => {
        modal.addEventListener('click', (e) => { if (e.target === modal) modal.classList.remove('active'); });
    });

    // First load: check the backend, then list arenas (public route).
    checkBackend().then(loadArenas);
    loadMyBookings();
});
