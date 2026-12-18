/* LEO service worker: makes the web app installable and usable offline (the UI; the AI itself needs internet). */
const CACHE = "leo-shell-v4";
const SHELL = [
  "./", "index.html", "manifest.webmanifest",
  "web/styles.css", "web/app.js", "web/standalone.js",
  "assets/leo_avatar_idle.png", "assets/leo_avatar_wave.png",
  "assets/leo_pwa_192.png", "assets/leo_pwa_512.png",
  "assets/leo_talking.mp4", "assets/leo_greet.mp4",
];

self.addEventListener("install", (e) => {
  e.waitUntil(
    caches.open(CACHE).then((c) => Promise.allSettled(SHELL.map((u) => c.add(u)))).then(() => self.skipWaiting())
  );
});

self.addEventListener("activate", (e) => {
  e.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

// Video needs HTTP Range answers; serve them out of the cached full file.
async function rangeResponse(req, res) {
  const buf = await res.arrayBuffer();
  const m = /bytes=(\d*)-(\d*)/.exec(req.headers.get("range") || "");
  const start = m && m[1] ? parseInt(m[1], 10) : 0;
  const end = m && m[2] ? parseInt(m[2], 10) : buf.byteLength - 1;
  return new Response(buf.slice(start, end + 1), {
    status: 206,
    headers: {
      "Content-Type": res.headers.get("Content-Type") || "video/mp4",
      "Content-Range": `bytes ${start}-${end}/${buf.byteLength}`,
      "Content-Length": String(end - start + 1),
    },
  });
}

self.addEventListener("fetch", (e) => {
  const req = e.request;
  const url = new URL(req.url);
  if (req.method !== "GET" || url.origin !== location.origin || url.pathname.includes("/api/")) return;
  e.respondWith(
    (async () => {
      const cache = await caches.open(CACHE);
      const cached = await cache.match(req, { ignoreSearch: true });
      const network = fetch(req.headers.has("range") ? new Request(req.url) : req)
        .then((r) => {
          if (r && r.ok && r.status === 200) cache.put(req.url.split("?")[0], r.clone());
          return r;
        })
        .catch(() => null);
      let res = cached || (await network);
      if (!res && req.mode === "navigate") res = await cache.match("index.html");
      if (!res) return new Response("Offline", { status: 503 });
      if (req.headers.has("range") && res.status === 200) return rangeResponse(req, res);
      return res;
    })()
  );
});

self.addEventListener("notificationclick", (e) => {
  e.notification.close();
  e.waitUntil(clients.matchAll({ type: "window" }).then((l) => (l[0] ? l[0].focus() : clients.openWindow("./"))));
});
