const CACHE_NAME = "campusiq-root-v3";

const APP_FILES = [
    "/",
    "/index.html",
    "/welcome.html",
    "/welcome.css",
    "/portals.html",
    "/index.css",
    "/manifest.json",
    "/campusiq-icon.svg"
];

self.addEventListener("install", event => {
    event.waitUntil(
        caches.open(CACHE_NAME).then(cache =>
            cache.addAll(APP_FILES)
        )
    );
    self.skipWaiting();
});

self.addEventListener("activate", event => {
    event.waitUntil(
        caches.keys().then(keys =>
            Promise.all(
                keys
                    .filter(key =>
                        key.startsWith("campusiq-root-") &&
                        key !== CACHE_NAME
                    )
                    .map(key => caches.delete(key))
            )
        )
    );
    self.clients.claim();
});

self.addEventListener("fetch", event => {
    if (event.request.method !== "GET") return;

    const url = new URL(event.request.url);

    if (url.origin !== self.location.origin) return;

    // Never cache API requests or private portal data.
    if (/\/api(?:\/|$)/i.test(url.pathname)) return;

    if (event.request.mode === "navigate") {
        event.respondWith(
            fetch(event.request).catch(async () =>
                await caches.match(event.request) ||
                await caches.match("/welcome.html")
            )
        );
    }
});
