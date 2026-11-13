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
 * TOKEN STORAGE — localStorage vs httpOnly cookies:
 * The JWT is stored in localStorage (key "af_token"). That is a
 * deliberate trade-off, documented honestly: an httpOnly cookie
 * would be safer (JavaScript — including any XSS payload — cannot
 * read it), but this API is stateless JWT auth with no cookie or
 * session endpoints, so the backend would have to change to support
 * cookies. The mitigation here is that user-controlled strings are
 * NEVER injected with innerHTML — every arena name, city, and chat
 * message is rendered with textContent / createElement. If cookie
 * auth is added later, swap `saveSession` / `loadSession` /
 * `clearSession` for cookie handling and nothing else changes.
 */

'use strict';

/* ------------------------------------------------------------------ */
/* Configuration                                                       */
/* ------------------------------------------------------------------ */

// Override with `window.ARENA_FINDER_API = "http://<host>:8080"` before
// this script loads, or set it in the browser console for a different host.
const API_BASE = (window.ARENA_FINDER_API || 'http://localhost:8080').replace(/\/$/, '');

const TOKEN_KEY = 'af_token';
const USER_KEY = 'af_user';

/* ------------------------------------------------------------------ */
/* State                                                               */
/* ------------------------------------------------------------------ */

const state = {
    token: localStorage.getItem(TOKEN_KEY) || null,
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

async function api(path, { method = 'GET', body = null, auth = true } = {}) {
    const headers = { 'Content-Type': 'application/json' };
    if (auth && state.token) headers['Authorization'] = 'Bearer ' + state.token;

    let res;
    try {
        res = await fetch(API_BASE + path, {
            method,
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
    // Flat login response from the API: { userId, token, email, name,
    // role, expiresIn }. The old frontend read data.user — which does
    // not exist — so every "successful" login left the user logged out.
    state.token = data.token;
    state.user = { id: data.userId, email: data.email, name: data.name, role: data.role };
    localStorage.setItem(TOKEN_KEY, data.token);
    localStorage.setItem(USER_KEY, JSON.stringify(state.user));
}

function clearSession() {
    state.token = null;
    state.user = null;
    localStorage.removeItem(TOKEN_KEY);
    localStorage.removeItem(USER_KEY);
}

function renderAuthHeader() {
    const container = $('auth-header-container');
    container.replaceChildren();
    if (state.user) {
        const label = el('span', 'Hi, ' + state.user.name + ' (' + state.user.role + ')', 'user-greeting');
        const logout = el('button', 'Logout', 'btn btn-outline');
        logout.addEventListener('click', () => {
            clearSession();
            renderAuthHeader();
            loadMyBookings();
            toast('Logged out.');
        });
        container.append(label, logout);
    } else {
        const login = el('button', 'Login', 'btn btn-outline');
        login.id = 'btn-login-open';
        login.addEventListener('click', () => openModal('login-modal'));
        const signup = el('button', 'Sign Up', 'btn btn-primary');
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

async function loadArenas() {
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
        const arenas = await api('/arenas' + query, { auth: false });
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
        state.arenas = arenas;
        state.arenaById = new Map(arenas.map((a) => [a.id, a]));
        buildFilterOptions(arenas);
        renderArenas(arenas);
        setBackendDown(false);
        if (!arenas.length) toast('No turfs found within 15 km of you. Try searching by city instead.');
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

function renderArenas(arenas) {
    const container = $('arenas-container');
    container.replaceChildren();
    const shown = applyClientFilters(arenas);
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
        let img;
        if (arena.photoUrl) {
            img = document.createElement('img');
            img.className = 'arena-card-img arena-card-photo';
            img.src = arena.photoUrl;
            img.alt = arena.name + ' — venue photo';
            img.loading = 'lazy';
        } else {
            img = el('div', null, 'arena-card-img arena-img-placeholder');
            img.appendChild(el('span', 'No photos yet', 'arena-img-note'));
        }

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

/** Rating display, e.g. "★ 4.7 (78 reviews)". Only when the arena
 *  has a real rating (Google Places, §13 D) — null rating returns
 *  null and the caller shows nothing at all, never a 0 or a
 *  made-up score. One decimal, like Playo/District listings; the
 *  stored value (e.g. 4.85) is the exact Places average. */
function ratingText(arena) {
    if (arena == null || arena.rating == null) return null;
    const stars = '★ ' + Number(arena.rating).toFixed(1);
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
    if (arena.photoUrl) {
        const photo = document.createElement('img');
        photo.className = 'detail-hero-photo';
        photo.src = arena.photoUrl;
        photo.alt = arena.name + ' — venue photo';
        container.appendChild(photo);
    } else {
        const hero = el('div', null, 'detail-hero arena-img-placeholder');
        hero.appendChild(el('span', 'No photos yet — photos come from the venue owner', 'detail-hero-note'));
        container.appendChild(hero);
    }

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
    price.append(el('span', 'Price / hour'), el('span', '₹' + arena.pricePerHour));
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
    sportsSection.appendChild(el('h3', 'Sports Available', 'detail-section-title'));
    sportsSection.appendChild(el('p', 'Click a sport to view its price chart.', 'detail-hint'));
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
    aboutSection.appendChild(el('h3', 'About Venue', 'detail-section-title'));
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
    if (!state.token) {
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

    try {
        // Field names match CreateBookingRequest exactly: date (not
        // bookingDate), startTime, endTime, arenaId.
        const booking = await api('/bookings', {
            method: 'POST',
            body: { arenaId: arena.id, date, startTime: start, endTime: end },
        });
        closeModal('booking-modal');
        toast('Booked! ' + arena.name + ' on ' + booking.date + ' ' +
            booking.startTime + '–' + booking.endTime + ' (₹' + booking.totalPrice + ').');
        showSection('bookings-section');
        loadMyBookings();
    } catch (e) {
        // 409 = the slot is already taken; 400 = bad date/time.
        toast('Booking failed: ' + e.message, 'error');
    }
}

/* ------------------------------------------------------------------ */
/* My bookings                                                         */
/* ------------------------------------------------------------------ */

async function loadMyBookings() {
    const tbody = $('bookings-tbody');
    if (!state.token) {
        tbody.replaceChildren();
        const row = document.createElement('tr');
        row.className = 'empty-state-row';
        const cell = document.createElement('td');
        cell.colSpan = 6;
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
        cell.colSpan = 6;
        cell.appendChild(el('p', 'Could not load bookings: ' + e.message, 'error-message'));
        row.appendChild(cell);
        tbody.appendChild(row);
    }
}

function renderBookings(bookings) {
    const tbody = $('bookings-tbody');
    tbody.replaceChildren();

    if (!bookings.length) {
        const row = document.createElement('tr');
        const cell = document.createElement('td');
        cell.colSpan = 6;
        cell.appendChild(el('p', 'No bookings yet — pick an arena and book a slot.', 'empty-state'));
        row.appendChild(cell);
        tbody.appendChild(row);
        return;
    }

    for (const bk of bookings) {
        // The API returns `date` (not bookingDate) and no arena name —
        // the name is looked up from the arenas loaded earlier.
        const arena = state.arenaById.get(bk.arenaId);
        const row = document.createElement('tr');

        const idCell = el('td', '#' + bk.id);
        const nameCell = el('td', arena ? arena.name : 'Arena #' + bk.arenaId);
        const whenCell = el('td', bk.date + ' ' + bk.startTime + '–' + bk.endTime);
        const priceCell = el('td', '₹' + bk.totalPrice);
        // Status as a visible chip, not plain text: CONFIRMED (green)
        // vs CANCELLED (red) must be unmistakable at a glance. The
        // class comes from the real status value, lowercased —
        // .status-tag.confirmed / .status-tag.cancelled in style.css.
        const statusCell = document.createElement('td');
        const chip = el('span', bk.status, 'status-tag ' + String(bk.status).toLowerCase());
        statusCell.appendChild(chip);

        const actionCell = document.createElement('td');
        if (bk.status === 'CONFIRMED') {
            const cancel = el('button', 'Cancel', 'btn btn-outline btn-sm');
            cancel.addEventListener('click', async () => {
                // Disable while the request is in flight: a double
                // click must not fire two cancels for one booking.
                cancel.disabled = true;
                try {
                    await api('/bookings/' + bk.id + '/cancel', { method: 'PUT' });
                    toast('Booking #' + bk.id + ' cancelled.');
                    // Re-loads the list, so the row flips to the
                    // CANCELLED chip and loses its Cancel button
                    // with no page reload.
                    loadMyBookings();
                } catch (e) {
                    cancel.disabled = false;
                    toast('Cancel failed: ' + e.message, 'error');
                }
            });
            actionCell.appendChild(cancel);
        }

        row.append(idCell, nameCell, whenCell, priceCell, statusCell, actionCell);
        tbody.appendChild(row);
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
    if (isFallback) {
        msg.appendChild(el('span', 'Answered by the local engine, using real arena and booking data.', 'message-time'));
    } else {
        msg.appendChild(el('span', 'Just now', 'message-time'));
    }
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
        const data = await api('/ai/chat', { method: 'POST', body: { message } });
        addChatMessage(data.response, 'assistant', data.fallback === true);
        // The AI may just have created a booking — refresh My
        // Bookings so it shows without a manual reload.
        if (state.token) loadMyBookings();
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

    // Navigation
    document.querySelectorAll('.nav-link[data-target]').forEach((link) => {
        link.addEventListener('click', (e) => {
            e.preventDefault();
            showSection(link.dataset.target);
            if (link.dataset.target === 'bookings-section') loadMyBookings();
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
